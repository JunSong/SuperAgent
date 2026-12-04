package com.superagent.requirement.mapping;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.superagent.core.provider.ModelRouter;
import com.superagent.core.usage.UsageContext;
import com.superagent.platform.provider.ModelCall;
import com.superagent.platform.settings.SettingsService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Asks a cheap model once to turn a server's {@code tools/list} into a mapping. Tools that delete are never offered
 * to the model and are reported back; a read operation on a tool that says it is not read-only is flagged. What comes
 * back is exactly the {@link ToolMapping} the runner uses.
 */
@Component
public class RequirementMappingAdvisor {

    private static final long SECONDS = 180;
    private static final int TOOL_CHARS = 2000;

    private static final Set<String> READ_OPS = Set.of("list", "get", "projects", "statuses");

    /** Names or descriptions that mean "this removes something": matched anywhere, so "delete_issue" and "删除" both hit. */
    private static final Pattern DELETION = Pattern.compile(
            "(?i)\\b(delete[sd]?|remov(e|es|ed|ing)|destroy(s|ed|ing)?|purge[sd]?|drop(s|ped|ping)?|trash(ed)?)"
                    + "\\b|删除|移除|清除");

    private final ObjectMapper json = ToolMapping.JSON;
    private final ModelCall call;
    private final SettingsService settings;
    private ModelRouter router; // null in tests: the default model

    public RequirementMappingAdvisor(ModelCall call, SettingsService settings) {
        this.call = call;
        this.settings = settings;
    }

    @Autowired(required = false)
    void setRouter(ModelRouter router) {
        this.router = router;
    }

    /**
     * {@code excluded}: names left out because they delete; {@code warnings}: read operations whose tool says it is
     * not read-only, so what is shown may change.
     */
    public record Proposal(ToolMapping mapping, List<String> excluded, List<String> warnings) {
    }

    public Proposal propose(List<JsonNode> tools) {
        List<JsonNode> usable = new ArrayList<>();
        List<String> excluded = new ArrayList<>();
        for (JsonNode tool : tools) {
            if (destructive(tool)) {
                excluded.add(tool.path("name").asText());
            } else {
                usable.add(tool);
            }
        }
        if (usable.isEmpty()) {
            throw new MappingException("工具清单里没有可用的读取工具，不能接入");
        }

        String answer = call.ask(cheapest(), prompt(usable), SECONDS, paying());
        ToolMapping proposed = ToolMapping.read(extractJson(answer));

        List<String> warnings = new ArrayList<>();
        List<String> dropped = new ArrayList<>();
        proposed.ops().forEach((name, op) -> {
            if (excluded.contains(op.tool())) {
                dropped.add(name);
                warnings.add("操作 " + name + " 用了会删除的工具 " + op.tool() + "，已去掉");
            }
        });
        ToolMapping mapping = dropped.isEmpty() ? proposed : proposed.without(Set.copyOf(dropped));
        mapping.checkRequired();
        mapping = new ToolMapping(toolsHash(usable), mapping.ops(), mapping.statusMap(), mapping.statusBack(),
                mapping.priorityMap());

        Map<String, JsonNode> byName = new java.util.HashMap<>();
        usable.forEach(tool -> byName.put(tool.path("name").asText(), tool));
        mapping.ops().forEach((name, op) -> {
            if (!READ_OPS.contains(name)) {
                return;
            }
            JsonNode annotations = byName.getOrDefault(op.tool(), json.createObjectNode()).path("annotations");
            if (annotations.has("readOnlyHint") && !annotations.path("readOnlyHint").asBoolean(true)) {
                warnings.add("操作 " + name + " 用的工具 " + op.tool() + " 声明了 readOnlyHint=false，读到的内容可能变化");
            }
        });
        return new Proposal(mapping, List.copyOf(excluded), List.copyOf(warnings));
    }

    public static boolean destructive(JsonNode tool) {
        if (tool.path("annotations").path("destructiveHint").asBoolean(false)) {
            return true;
        }
        String text = (tool.path("name").asText() + " " + tool.path("title").asText() + " "
                + tool.path("description").asText()).toLowerCase(Locale.ROOT);
        return DELETION.matcher(text).find();
    }

    private String prompt(List<JsonNode> tools) {
        ObjectNode listed = json.createObjectNode();
        tools.forEach(tool -> listed.set(tool.path("name").asText(), clip(tool)));
        return """
                你在把一个外部需求系统的 MCP 工具清单，翻译成 SuperAgent 能直接执行的对照表。只输出一个 JSON，不要解释。

                我们的操作：
                - list（必需）：列出某个项目全部需求，可分页。参数模板里用 {{project}}，翻页用 {{offset}}。
                - get（必需）：按对方编号读一条的全部。参数模板里用 {{key}}。
                - create / update / transition / statuses / projects：有合适的工具就写，没有就不写。

                对照表的形状（字段名照抄）：
                {
                  "toolsHash": "",
                  "ops": {
                    "list": {"tool": "工具名", "args": {"固定参数": "固定值", "项目参数": "{{project}}"},
                             "items": "$.列表字段[*]",
                             "fields": {"key": "$.编号", "title": "$.标题", "status": "$.状态", "priority": "$.优先级",
                                        "description": "$.说明"},
                             "next": {"offset": "$.下一页偏移字段", "until": "$.总数"}},
                    "get": {"tool": "工具名", "args": {"编号参数": "{{key}}"},
                            "fields": {"description": "$.说明"}},
                    "create": {"tool": "工具名", "args": {"标题参数": "{{title}}", "说明参数": "{{description}}"},
                               "returns": {"key": "$.新编号"}},
                    "transition": {"tool": "工具名", "args": {"编号参数": "{{key}}", "状态参数": "{{statusExternal}}"}}
                  },
                  "statusMap": {"对方状态原文": "todo/doing/done/parked"},
                  "statusBack": {"todo": "对方状态原文", "doing": "...", "done": "...", "parked": "..."},
                  "priorityMap": {"对方优先级原文": "high/normal/low"}
                }

                规则：
                1. 参数模板只能出现 {{project}}、{{key}}、{{title}}、{{description}}、{{statusExternal}}、{{priorityExternal}}、{{note}}、{{offset}} 和固定值，不能有其他占位符。
                2. 返回字段只写取值路径，支持 $.a.b、$.a[*]、$.a[0]，不要写函数、过滤或运算。
                3. 对方没有的操作就别写；list 和 get 必须有，没有就说明不能接入。
                4. 状态和优先级照对方原文写进映射。

                工具清单：
                %s
                """.formatted(listed);
    }

    private JsonNode clip(JsonNode tool) {
        ObjectNode copy = json.createObjectNode();
        copy.put("name", tool.path("name").asText());
        copy.put("description", clipText(tool.path("description").asText(), TOOL_CHARS));
        copy.set("inputSchema", tool.path("inputSchema"));
        if (tool.has("outputSchema")) {
            copy.set("outputSchema", tool.get("outputSchema"));
        }
        if (tool.has("annotations")) {
            copy.set("annotations", tool.get("annotations"));
        }
        return copy;
    }

    private static String clipText(String text, int max) {
        return text.length() <= max ? text : text.substring(0, max) + "…";
    }

    private String extractJson(String answer) {
        String text = answer == null ? "" : answer.strip();
        int start = text.indexOf('{');
        int end = text.lastIndexOf('}');
        if (start < 0 || end <= start) {
            throw new MappingException("模型没有给出对照表 JSON");
        }
        return text.substring(start, end + 1);
    }

    private UsageContext paying() {
        return new UsageContext(null, UsageContext.SOURCE_REQUIREMENT, null, null, null, null);
    }

    private String cheapest() {
        return Optional.ofNullable(router).flatMap(ModelRouter::cheapest).map(ModelRouter.ModelChoice::model)
                .orElseGet(settings::agentDefaultModel);
    }

    /** sha256 over the tools we would rely on, keys sorted, so any change to a used tool's shape shows up. */
    public static String toolsHash(List<JsonNode> tools) {
        List<JsonNode> sorted = new ArrayList<>(tools);
        sorted.sort(java.util.Comparator.comparing(t -> t.path("name").asText()));
        ArrayNode array = ToolMapping.JSON.createArrayNode();
        sorted.forEach(array::add);
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(canonical(array).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String canonical(JsonNode node) {
        if (node.isObject()) {
            List<String> names = new ArrayList<>();
            node.fieldNames().forEachRemaining(names::add);
            names.sort(String::compareTo);
            StringBuilder out = new StringBuilder("{");
            for (int i = 0; i < names.size(); i++) {
                if (i > 0) {
                    out.append(',');
                }
                out.append(quote(names.get(i))).append(':').append(canonical(node.get(names.get(i))));
            }
            return out.append('}').toString();
        }
        if (node.isArray()) {
            StringBuilder out = new StringBuilder("[");
            for (int i = 0; i < node.size(); i++) {
                if (i > 0) {
                    out.append(',');
                }
                out.append(canonical(node.get(i)));
            }
            return out.append(']').toString();
        }
        return node.isTextual() ? quote(node.asText()) : node.toString();
    }

    private static String quote(String text) {
        try {
            return ToolMapping.JSON.writeValueAsString(text);
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
