package com.superagent.worktypes;

import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import org.yaml.snakeyaml.error.YAMLException;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Reading a work type's text: the {@code worktype:} block at the top, then the guide. */
public final class WorkTypes {

    static final String OVERVIEW = "这类工作是什么";
    private static final Pattern BLOCK = Pattern.compile("(?s)\\A\\s*---\\s*\\n(.*?)\\n---\\s*(?:\\n|\\z)");
    private static final Pattern KEY = Pattern.compile("[a-z][a-z0-9_-]{0,31}");

    private WorkTypes() {
    }

    /** Whether a skill's text is a work type (its opening block has a {@code worktype:} line). */
    public static boolean isWorkType(String content) {
        Matcher m = BLOCK.matcher(content == null ? "" : content);
        return m.find() && m.group(1).lines().anyMatch(l -> l.startsWith("worktype:"));
    }

    /** The text without its opening block (a work type's or a genre pack's): what a model reads as a standard. */
    public static String body(String content) {
        String c = content == null ? "" : content;
        Matcher m = BLOCK.matcher(c);
        return m.find() ? c.substring(m.end()).strip() : c.strip();
    }

    /** The text of the {@code ## title} section (up to the next {@code ## }), or "". */
    static String section(String guide, String title) {
        if (guide == null || title == null) {
            return "";
        }
        Matcher m = Pattern.compile("(?ms)^##\\s+" + Pattern.quote(title.strip()) + "\\s*$(.*?)(?=^##\\s|\\z)").matcher(guide);
        return m.find() ? m.group(1).strip() : "";
    }

    /**
     * Parses a work type; a mistake in the block is an {@link IllegalArgumentException} that says what to fix, in
     * words a person (or the agent writing it) can act on.
     */
    /**
     * The checks and review perspectives a work type may name (what the installed plugins register); {@link #ANY}
     * takes every name as given (a task reading back the copy it was made with).
     */
    public record Known(java.util.Set<String> checks, java.util.Set<String> reviewers) {
    }

    public static final Known ANY = null;

    public static WorkType parse(String id, String name, String description, String space, boolean builtIn, boolean enabled,
                                 boolean canWrite, String content) {
        return parse(id, name, description, space, builtIn, enabled, canWrite, content, ANY);
    }

    public static WorkType parse(String id, String name, String description, String space, boolean builtIn, boolean enabled,
                                 boolean canWrite, String content, Known known) {
        Matcher m = BLOCK.matcher(content == null ? "" : content);
        if (!m.find()) {
            throw new WorkTypeException(name, "开头要有一段用 --- 包起来的配置，里面写 worktype 和 steps");
        }
        Object raw;
        try {
            raw = new Yaml(new SafeConstructor(new LoaderOptions())).load(m.group(1));
        } catch (YAMLException e) {
            throw new WorkTypeException(name, "配置不是合法的 YAML：" + firstLine(e.getMessage()));
        }
        if (!(raw instanceof Map<?, ?> map) || !map.containsKey("worktype")) {
            throw new WorkTypeException(name, "配置里要有 worktype 一行");
        }
        Object stepsRaw = map.get("steps");
        if (!(stepsRaw instanceof List<?> list) || list.isEmpty()) {
            throw new WorkTypeException(name, "配置里要有 steps，至少一步");
        }
        List<WorkType.Step> steps = new ArrayList<>();
        Set<String> keys = new HashSet<>();
        for (Object o : list) {
            if (!(o instanceof Map<?, ?> st)) {
                throw new WorkTypeException(name, "steps 的每一项要写 key、name、do");
            }
            String key = str(st.get("key"));
            String stepName = str(st.get("name"));
            if (key == null || !KEY.matcher(key).matches()) {
                throw new WorkTypeException(name, "每一步要有 key：小写英文字母开头，如 goal、write");
            }
            if (!keys.add(key)) {
                throw new WorkTypeException(name, "步骤的 key 重复了：" + key);
            }
            if (stepName == null) {
                throw new WorkTypeException(name, "步骤 " + key + " 要有 name（显示给人看的名字）");
            }
            WorkType.Action action = action(name, key, str(st.get("do")));
            List<List<String>> sections = sections(st.get("sections"));
            List<String> checks = strings(st.get("checks"));
            List<String> reviewers = strings(st.get("reviewers"));
            boolean evidence = Boolean.TRUE.equals(st.get("evidence"));
            only(name, key, action, WorkType.Action.WRITE, "sections", !sections.isEmpty());
            only(name, key, action, WorkType.Action.WRITE, "checks", !checks.isEmpty());
            only(name, key, action, WorkType.Action.WORK, "evidence", evidence);
            only(name, key, action, WorkType.Action.REVIEW, "reviewers", !reviewers.isEmpty());
            if (known != null) {
                checks.stream().filter(c -> !known.checks().contains(c)).findFirst().ifPresent(c -> {
                    throw new WorkTypeException(name, "步骤 " + key + " 的 checks 里没有「" + c + "」，能用的是：" + String.join("、", known.checks()));
                });
                reviewers.stream().filter(r -> !known.reviewers().contains(r)).findFirst().ifPresent(r -> {
                    throw new WorkTypeException(name, "步骤 " + key + " 的 reviewers 里没有「" + r + "」，能用的是：" + String.join("、", known.reviewers()));
                });
            }
            steps.add(new WorkType.Step(key, stepName, action, strings(st.get("standards")), str(st.get("done")), sections,
                    checks, evidence, reviewers));
        }
        long writes = steps.stream().filter(s -> s.action() == WorkType.Action.WRITE).count();
        long reviews = steps.stream().filter(s -> s.action() == WorkType.Action.REVIEW).count();
        if (writes > 1 || reviews > 1) {
            throw new WorkTypeException(name, "do: write 和 do: review 各最多一步");
        }
        if (reviews == 1 && writes == 0 && steps.stream().noneMatch(s -> s.action() == WorkType.Action.WORK)) {
            throw new WorkTypeException(name, "review 之前要有做事的步骤（do: work 或 do: write）");
        }
        if (steps.get(steps.size() - 1).action() != WorkType.Action.DELIVER) {
            steps.add(new WorkType.Step("deliver", "交付", WorkType.Action.DELIVER, List.of(), "交付了", List.of(), List.of(), false, List.of()));
        }
        boolean evidenceKept = steps.stream().anyMatch(WorkType.Step::evidence);
        if (steps.stream().anyMatch(s -> s.checks().contains("evidence_ids")) && !evidenceKept) {
            throw new WorkTypeException(name, "用了 evidence_ids 检查，就要有一步写 evidence: true（记证据日志）");
        }
        WorkType.Repo repo = repo(name, str(map.get("repo")));
        List<String> acceptance = strings(map.get("acceptance"));
        if (reviews == 1 && acceptance.isEmpty()) {
            throw new WorkTypeException(name, "有 review 步骤时要写 acceptance（验收标准，一行一条）");
        }
        List<String> deliverables = strings(map.get("deliverables")).stream()
                .map(d -> d.strip().toLowerCase(Locale.ROOT).replaceFirst("^\\.", "")).toList();
        return new WorkType(id, name, description, space, builtIn, enabled, canWrite, str(map.get("deliverable")),
                deliverables, acceptance, List.copyOf(steps), body(content), content, repo);
    }

    private static void only(String name, String key, WorkType.Action action, WorkType.Action allowed, String field, boolean present) {
        if (present && action != allowed) {
            throw new WorkTypeException(name, "只有 do: " + allowed.name().toLowerCase(Locale.ROOT) + " 的步骤能写 " + field + "（步骤 " + key + "）");
        }
    }

    private static WorkType.Repo repo(String name, String value) {
        if (value == null) {
            return WorkType.Repo.NONE;
        }
        return switch (value.toLowerCase(Locale.ROOT)) {
            case "required", "true" -> WorkType.Repo.REQUIRED;
            case "optional" -> WorkType.Repo.OPTIONAL;
            case "none", "false" -> WorkType.Repo.NONE;
            default -> throw new WorkTypeException(name, "repo 只能是 required、optional 或 none");
        };
    }

    /** Each entry a name, or a list of names any of which a heading may contain. */
    private static List<List<String>> sections(Object o) {
        if (!(o instanceof List<?> l)) {
            List<String> one = strings(o);
            return one.isEmpty() ? List.of() : List.of(one);
        }
        List<List<String>> out = new ArrayList<>();
        for (Object e : l) {
            List<String> names = strings(e);
            if (!names.isEmpty()) {
                out.add(names);
            }
        }
        return out;
    }

    private static WorkType.Action action(String name, String key, String value) {
        if (value == null) {
            throw new WorkTypeException(name, "步骤 " + key + " 要写 do：confirm、work、write、review 或 deliver");
        }
        try {
            return WorkType.Action.valueOf(value.strip().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new WorkTypeException(name, "步骤 " + key + " 的 do 写成了「" + value + "」，只能是 confirm、work、write、review 或 deliver");
        }
    }

    private static String str(Object o) {
        if (o == null) {
            return null;
        }
        String s = String.valueOf(o).strip();
        return s.isEmpty() ? null : s;
    }

    private static List<String> strings(Object o) {
        if (o == null) {
            return List.of();
        }
        if (o instanceof List<?> l) {
            return l.stream().map(WorkTypes::str).filter(java.util.Objects::nonNull).toList();
        }
        String s = str(o);
        return s == null ? List.of() : List.of(s);
    }

    private static String firstLine(String s) {
        return s == null ? "" : s.lines().findFirst().orElse("").strip();
    }
}
