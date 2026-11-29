package com.superagent.task;

import com.fasterxml.jackson.databind.JsonNode;
import com.superagent.core.task.TaskKind;
import com.superagent.runtime.mcp.McpToolException;

import java.util.Locale;

/**
 * How an agent says which kind of task it creates: special kinds first (coding, subtitles, complex), then a work type,
 * and general only when nothing fits. Shared by the tools that create tasks.
 */
public final class TaskKinds {

    /** For a tool's {@code kind} field. */
    public static final String DESCRIPTION = "任务类型，按这个顺序选，选中就停："
            + "① 特殊类型——coding = 在一个代码仓库里写或改代码（要给 repo），平台在单独的工作区里按「需求 → 环境 → 规格（用户确认）→ 开发 → "
            + "验证（平台自己跑命令，失败自动修）→ 独立审查 → 交付」执行，做完合并回本地分支或开 PR；"
            + "subtitle = 把一段音频或视频做成字幕（原话转写，不翻译），说明里给音频和参考资料的文件 id；"
            + "complex = 大到要拆成多块同时做的研究或执行，先拆子任务并行，全部完成后自动汇总。"
            + "② worktype = 要做的事对得上某个工作类型（先用 worktype_list 看：写技术方案、写技术调研、写公众号文章、写长文，"
            + "以及公司和用户自己整理的），平台按它规定的步骤和每一步的规范执行，同时要填 work_type；写文档、报告、文章都选它。"
            + "③ general = 以上都对不上的其他工作，直接执行。";

    /** For create_task's {@code work_type} field. */
    public static final String WORK_TYPE_DESCRIPTION = "kind=worktype 时必填：工作类型的名字（worktype_list 列出的，如「写技术方案」）。"
            + "任务按它的步骤执行，每一步带着它规定的规范，最后按它的验收标准检查。";

    /**
     * What goes in the request's genre field: a work type task's work type (they share the field: each kind reads only
     * its own), else a writing task's genre, or null.
     */
    public static String genre(JsonNode args) {
        String field = "worktype".equals(args.path("kind").asText("").strip().toLowerCase(Locale.ROOT)) ? "work_type" : "genre";
        String v = args.path(field).asText("").strip();
        return v.isEmpty() ? null : v;
    }

    /** The {@code kind} the agent passed, as a stored kind name; anything else is refused. */
    public static String require(JsonNode args) {
        String v = args.path("kind").asText("").strip().toLowerCase(Locale.ROOT);
        if (v.equals("coding") || v.equals("general") || v.equals("complex") || v.equals("subtitle")
                || v.equals("article") || v.equals("worktype")) {
            return v;
        }
        throw new McpToolException("kind 必须是 coding、subtitle、complex、worktype 或 general：写或改代码选 coding，做字幕选 subtitle，"
                + "要拆成多块同时做选 complex，对得上某个工作类型选 worktype（并填 work_type），都对不上选 general。（旧写法 article 也能用，会按对应的工作类型执行）");
    }

    public static String label(String stored) {
        return switch (TaskKind.fromStorage(stored)) {
            case CODING -> "编码";
            case COMPLEX -> "复杂";
            case SUBTITLE -> "字幕";
            case ARTICLE -> "写作";
            case WORKTYPE -> "工作类型";
            default -> "普通";
        };
    }

    private TaskKinds() {
    }
}
