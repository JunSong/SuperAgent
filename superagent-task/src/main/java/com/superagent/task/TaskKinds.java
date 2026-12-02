package com.superagent.task;

import com.fasterxml.jackson.databind.JsonNode;
import com.superagent.plugin.api.TaskKindPlugin;
import com.superagent.runtime.mcp.McpToolException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.stream.Collectors;

/**
 * How an agent says which kind of task it creates: the special kinds the plugins bring first, then a work type, and
 * general only when nothing fits. Shared by the tools that create tasks.
 */
@Component
public class TaskKinds {

    /** Kinds the core runs itself; every other kind comes from a plugin. */
    static final String GENERAL = "general", WORKTYPE = "worktype";

    /** For create_task's {@code work_type} field. */
    public static final String WORK_TYPE_DESCRIPTION = "kind=worktype 时必填：工作类型的名字（worktype_list 列出的，如「写技术方案」）。"
            + "任务按它的步骤执行，每一步带着它规定的规范，最后按它的验收标准检查。";

    private final List<TaskKindPlugin> special;

    @Autowired
    public TaskKinds(List<TaskKindPlugin> harnesses) {
        special = harnesses.stream().filter(h -> !GENERAL.equals(h.kind()) && !WORKTYPE.equals(h.kind())
                && !h.description().isBlank()).toList();
    }

    /** No plugins: the core's own kinds only (tests). */
    public static TaskKinds core() {
        return new TaskKinds(List.of());
    }

    /** For a tool's {@code kind} field. */
    public String description() {
        List<String> first = special.stream().map(TaskKindPlugin::description).toList();
        return "任务类型，按这个顺序选，选中就停：" + (first.isEmpty() ? "" : "① 特殊类型——" + String.join("；", first) + "。")
                + "② worktype = 要做的事对得上某个工作类型（先用 worktype_list 看：写技术方案、写技术调研、写公众号文章、写长文，"
                + "以及公司和用户自己整理的），平台按它规定的步骤和每一步的规范执行，同时要填 work_type；写文档、报告、文章都选它。"
                + "③ general = 以上都对不上的其他工作，直接执行。";
    }

    /** The {@code kind} the agent passed, as a stored kind name; anything else is refused. */
    public String require(JsonNode args) {
        String v = args.path("kind").asText("").strip().toLowerCase(Locale.ROOT);
        if (v.equals(GENERAL) || v.equals(WORKTYPE) || special.stream().anyMatch(h -> h.kind().equals(v))) {
            return v;
        }
        String kinds = special.stream().map(TaskKindPlugin::kind).collect(Collectors.joining("、"));
        throw new McpToolException("kind 必须是 " + (kinds.isEmpty() ? "" : kinds + "、") + "worktype 或 general："
                + "对得上特殊类型就用它，对得上某个工作类型选 worktype（并填 work_type），都对不上选 general。");
    }

    /** Whether a kind's tasks work on code: the platform treats their confirmations as the user's own. */
    public boolean codes(String kind) {
        String k = kind == null ? "" : kind.strip().toLowerCase(Locale.ROOT);
        return special.stream().anyMatch(h -> h.kind().equals(k) && h.codes());
    }

    /** Whether a kind splits its work into subtasks (a plugin's SubtaskKind). */
    public boolean splits(String kind) {
        return kind != null && special.stream().anyMatch(h -> h.kind().equals(kind.strip().toLowerCase(Locale.ROOT))
                && h instanceof com.superagent.plugin.api.SubtaskKind);
    }

    public String label(String stored) {
        String k = stored == null ? GENERAL : stored.strip().toLowerCase(Locale.ROOT);
        return switch (k) {
            case WORKTYPE -> "工作类型";
            default -> special.stream().filter(h -> h.kind().equals(k)).map(TaskKindPlugin::label).findFirst().orElse("普通");
        };
    }

    /** What goes in the request's genre field: a work type task's work type, or null. */
    public static String genre(JsonNode args) {
        if (!WORKTYPE.equals(args.path("kind").asText("").strip().toLowerCase(Locale.ROOT))) {
            return null;
        }
        String v = args.path("work_type").asText("").strip();
        return v.isEmpty() ? null : v;
    }
}
