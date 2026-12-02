package com.superagent.requirement;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.superagent.core.provider.ModelRouter;
import com.superagent.core.requirement.Requirement;
import com.superagent.core.requirement.RequirementPriority;
import com.superagent.core.usage.UsageContext;
import com.superagent.platform.provider.ModelCall;
import com.superagent.platform.settings.SettingsService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

/**
 * The model work behind a requirement: filling in a one-line one (what done looks like, priority, tags), and checking a
 * finished one against its description. Filling in runs on the cheapest model; checking on the conversations' model,
 * since a wrong "done" is the costly mistake. Both are billed to the requirement's owner.
 */
@Component
public class RequirementAssistant {

    private static final long REFINE_SECONDS = 120;
    private static final long CHECK_SECONDS = 240;
    private static final int OUTPUT_CHARS = 3000;
    private final ObjectMapper json = new ObjectMapper();
    private final ModelCall call;
    private final SettingsService settings;
    private ModelRouter router; // null in tests: the default model

    public RequirementAssistant(ModelCall call, SettingsService settings) {
        this.call = call;
        this.settings = settings;
    }

    @Autowired(required = false)
    void setRouter(ModelRouter router) {
        this.router = router;
    }

    /** What a refinement adds: a fuller description (null when the given one is enough), a priority, tags. */
    public record Refinement(String description, RequirementPriority priority, List<String> tags) {
    }

    /** {@code done}: the description is met; {@code summary}: what was done, or what is still missing. */
    public record Verdict(boolean done, String summary) {
    }

    public Refinement refine(Requirement r, List<String> vocabulary) {
        String answer = call.ask(cheapest(), """
                你在整理项目里的一条需求，让人一眼看懂「做什么、怎样算做完」。

                标题：%s
                说明：%s

                项目里已经用过的标签（优先从这里挑）：%s

                要求：
                1. description：如果说明已经写清做什么、怎样算做完，原样返回 null；否则写一段简短的 Markdown：先一两句说要做成什么，再用「做完的标准」列 2–5 条可核对的点。不要编造标题里没有的要求，拿不准的写成待确认。
                2. priority：high / normal / low。只有影响线上、阻塞别人或有明确截止时间才是 high。
                3. tags：1–3 个短词（每个不超过 8 个字），先从已有标签里挑，挑不到合适的才新造；不要同义词。

                只输出一个 JSON：{"description": "..." 或 null, "priority": "...", "tags": ["..."]}
                """.formatted(r.title(), blank(r.description()) ? "（无）" : r.description(),
                vocabulary.isEmpty() ? "（还没有）" : String.join("、", vocabulary)),
                REFINE_SECONDS, paying(r));
        JsonNode node = parse(answer);
        String description = node.path("description").isTextual() ? node.path("description").asText().strip() : null;
        RequirementPriority priority = switch (node.path("priority").asText("normal").toLowerCase(Locale.ROOT)) {
            case "high" -> RequirementPriority.HIGH;
            case "low" -> RequirementPriority.LOW;
            default -> RequirementPriority.NORMAL;
        };
        List<String> tags = new ArrayList<>();
        node.path("tags").forEach(t -> tags.add(t.asText()));
        return new Refinement(blank(description) ? null : description, priority, tags);
    }

    /** {@code outputs}: each task's title and what it ended with. */
    public Verdict check(Requirement r, List<String> outputs) {
        String answer = call.ask(chatModel(), """
                你是项目的主 Agent，要判断一条需求是不是真的做完了。只看说明里要求的东西，不要加新要求。

                需求：%s
                说明：
                %s

                为它做的任务和各自的结果：
                %s

                逐条对照说明（尤其是「做完的标准」），结果里能找到依据的才算做到。
                只输出一个 JSON：{"done": true 或 false, "summary": "做到的：……；还差的：……（做完了就只写做到了什么）"}
                """.formatted(r.title(), blank(r.description()) ? "（无，按标题判断）" : r.description(),
                String.join("\n\n", outputs)), CHECK_SECONDS, paying(r));
        JsonNode node = parse(answer);
        return new Verdict(node.path("done").asBoolean(false), node.path("summary").asText("").strip());
    }

    static String clip(String s) {
        return s == null ? "" : s.length() <= OUTPUT_CHARS ? s : s.substring(0, OUTPUT_CHARS) + "…（后面省略）";
    }

    private JsonNode parse(String answer) {
        String a = answer == null ? "" : answer.strip();
        int start = a.indexOf('{');
        int end = a.lastIndexOf('}');
        if (start < 0 || end <= start) {
            throw new IllegalStateException("模型没有按格式回答");
        }
        try {
            return json.readTree(a.substring(start, end + 1));
        } catch (java.io.IOException e) {
            throw new IllegalStateException("模型没有按格式回答", e);
        }
    }

    private UsageContext paying(Requirement r) {
        return new UsageContext(r.owner(), UsageContext.SOURCE_REQUIREMENT, null, null, null, null);
    }

    private String cheapest() {
        return Optional.ofNullable(router).flatMap(ModelRouter::cheapest).map(ModelRouter.ModelChoice::model)
                .orElseGet(settings::agentDefaultModel);
    }

    private String chatModel() {
        List<String> models = router == null ? List.of() : router.chatModels();
        return models.isEmpty() ? settings.agentDefaultModel() : models.get(0);
    }

    private static boolean blank(String s) {
        return s == null || s.isBlank();
    }
}
