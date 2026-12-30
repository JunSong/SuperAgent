package com.superagent.cost;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.superagent.core.settings.SystemSettingStore;
import com.superagent.core.usage.UsageContext;
import com.superagent.platform.provider.ModelCall;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * A small optional evaluation set per kind of work, and the record of which model passed it. It is a quick smoke
 * check, not a gate: approving a capability proposal no longer waits for it, and an admin runs it by hand when they
 * want to confirm a model answers in the expected format.
 */
@Service
public class ModelEvaluations {

    private static final Logger log = LoggerFactory.getLogger(ModelEvaluations.class);
    static final String SET = "route.eval.set";
    static final String RESULTS = "route.eval.results";
    /** One prompt: what to ask, and text the answer must contain (empty: only that it answered). */
    public record Prompt(String prompt, String expect) {
    }

    /** One run of a model against a tag's prompts: {@code passed} of {@code total}. */
    public record Result(String model, String tag, int passed, int total, Instant at) {
        public boolean ok() {
            return total > 0 && passed == total;
        }
    }

    private final SystemSettingStore store;
    private final ObjectMapper json = new ObjectMapper();
    private ModelCall call; // null in tests: nothing can be run

    public ModelEvaluations(SystemSettingStore store) {
        this.store = store;
    }

    @Autowired(required = false)
    void setCall(ModelCall call) {
        this.call = call;
    }

    public Map<String, List<Prompt>> set() {
        Map<String, List<Prompt>> out = new LinkedHashMap<>();
        String text = store.all().get(SET);
        if (text == null || text.isBlank()) {
            return out;
        }
        try {
            var root = json.readTree(text);
            root.fields().forEachRemaining(tag -> {
                List<Prompt> prompts = new ArrayList<>();
                tag.getValue().forEach(p -> prompts.add(new Prompt(p.path("prompt").asText(""),
                        p.path("expect").asText(""))));
                out.put(tag.getKey(), prompts);
            });
        } catch (Exception e) {
            log.warn("skipping a malformed evaluation set: {}", e.getMessage());
        }
        return out;
    }

    /** Saves the set: at most ten prompts per tag, none blank. */
    public Map<String, List<Prompt>> saveSet(Map<String, List<Prompt>> set) {
        set.forEach((tag, prompts) -> {
            if (!com.superagent.core.routing.ModelCapability.TAGS.contains(tag)) {
                throw new IllegalArgumentException("不支持的能力标签：" + tag);
            }
            if (prompts == null || prompts.isEmpty()) {
                return;
            }
            if (prompts.size() > 10) {
                throw new IllegalArgumentException("每个标签最多 10 条评测题");
            }
            prompts.forEach(p -> {
                if (p.prompt() == null || p.prompt().isBlank()) {
                    throw new IllegalArgumentException("评测题不能为空");
                }
            });
        });
        try {
            Map<String, Object> out = new LinkedHashMap<>();
            set.forEach((tag, prompts) -> out.put(tag, prompts == null ? List.of() : prompts.stream()
                    .map(p -> Map.of("prompt", p.prompt(), "expect", p.expect() == null ? "" : p.expect()))
                    .toList()));
            store.put(SET, json.writeValueAsString(out));
        } catch (Exception e) {
            throw new IllegalStateException("评测集保存失败：" + e.getMessage(), e);
        }
        return set();
    }

    /** Runs the model against the tag's prompts and keeps the outcome; empty when the tag has no prompts. */
    public Optional<Result> evaluate(String model, String tag) {
        List<Prompt> prompts = set().getOrDefault(tag, List.of());
        if (prompts.isEmpty()) {
            return Optional.empty();
        }
        if (call == null) {
            throw new IllegalStateException("这个部署没有可调用的模型，无法评测");
        }
        int passed = 0;
        for (Prompt p : prompts) {
            try {
                String answer = call.ask(model, p.prompt(), 120,
                        new UsageContext(null, UsageContext.SOURCE_MODEL_CHOICE, null, null, null, null));
                if (answer != null && (p.expect().isBlank()
                        || answer.toLowerCase(java.util.Locale.ROOT).contains(p.expect().toLowerCase(java.util.Locale.ROOT)))) {
                    passed++;
                }
            } catch (RuntimeException e) {
                log.warn("evaluation prompt for {} failed: {}", model, e.getMessage());
            }
        }
        Result result = new Result(model, tag, passed, prompts.size(), Instant.now());
        List<Result> all = results();
        all.removeIf(r -> r.model().equals(model) && r.tag().equals(tag));
        all.add(result);
        saveResults(all);
        return Optional.of(result);
    }

    public List<Result> results() {
        List<Result> out = new ArrayList<>();
        String text = store.all().get(RESULTS);
        if (text == null || text.isBlank()) {
            return out;
        }
        try {
            for (var node : json.readTree(text)) {
                out.add(new Result(node.path("model").asText(""), node.path("tag").asText(""),
                        node.path("passed").asInt(), node.path("total").asInt(),
                        Instant.ofEpochMilli(node.path("at").asLong(0))));
            }
        } catch (Exception e) {
            log.warn("skipping malformed evaluation results: {}", e.getMessage());
        }
        return out;
    }

    /** Whether this model has passed its tag's set, when the company keeps one; false until it has been run and passed. */
    public boolean passed(String model, String tag) {
        if (set().getOrDefault(tag, List.of()).isEmpty()) {
            return true;
        }
        return results().stream().anyMatch(r -> r.model().equals(model) && r.tag().equals(tag) && r.ok());
    }

    private void saveResults(List<Result> all) {
        List<Map<String, Object>> rows = new ArrayList<>();
        all.forEach(r -> rows.add(Map.of("model", r.model(), "tag", r.tag(), "passed", r.passed(),
                "total", r.total(), "at", r.at().toEpochMilli())));
        try {
            store.put(RESULTS, json.writeValueAsString(rows));
        } catch (Exception e) {
            throw new IllegalStateException("评测结果保存失败：" + e.getMessage(), e);
        }
    }
}
