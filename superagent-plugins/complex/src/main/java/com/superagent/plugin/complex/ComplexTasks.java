package com.superagent.plugin.complex;

import com.superagent.core.task.Task;
import com.superagent.core.task.TaskStatus;
import com.superagent.plugin.api.SettingSpec;
import com.superagent.plugin.api.SubtaskKind;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.function.Function;

/**
 * Complex tasks: work too big for one go. The first turn splits it into subtasks that run side by side; once they are
 * all over the task gets their results and sums up, handing out a few more where one that mattered failed.
 */
@Component
public class ComplexTasks implements SubtaskKind {

    /** Marks the message that hands it its subtasks' results; counting them counts the rounds. */
    static final String SUMMARY_MARK = "【子任务汇总】";
    static final String MAX_SUBTASKS = "max-subtasks", MAX_PARALLEL = "max-parallel";
    private static final int ALL_RESULTS_CHARS = 60_000;
    private static final int ONE_RESULT_CHARS = 12_000;

    @Override
    public String kind() {
        return "complex";
    }

    @Override
    public String label() {
        return "复杂";
    }

    @Override
    public String description() {
        return "complex = 大到要拆成多块同时做的研究或执行，先拆子任务并行，全部完成后自动汇总";
    }

    @Override
    public String modelHint() {
        return "要拆成子任务并汇总结论的复杂任务（计划和汇总决定一切）";
    }

    @Override
    public List<SettingSpec> settings() {
        return List.of(
                SettingSpec.integer(MAX_SUBTASKS, "最多拆几个子任务", "一个复杂任务最多派出的子任务数（为失败的补派不算在内）。", 10, 1, 50),
                SettingSpec.integer(MAX_PARALLEL, "同时跑几个子任务", "一个复杂任务的子任务最多同时运行几个，其余排队。", 5, 1, 20));
    }

    @Override
    public Limits limits(Function<String, String> setting) {
        return new Limits(number(setting.apply(MAX_SUBTASKS), 10), number(setting.apply(MAX_PARALLEL), 5));
    }

    private static int number(String v, int fallback) {
        try {
            return v == null || v.isBlank() ? fallback : (int) Double.parseDouble(v.strip());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    @Override
    public boolean isSummary(String message) {
        return message != null && message.startsWith(SUMMARY_MARK);
    }

    @Override
    public String plan(String brief, Limits limits) {
        return """
                你在执行一个复杂任务。你的工作分两步：先拆分、派出子任务；子任务全部结束后，你会收到它们的结果，再汇总出最终结论。

                ## 这一轮：拆分
                1. 理解下面的任务说明，把工作拆成若干个彼此独立、可以同时进行的子任务（最多 %d 个，同时运行 %d 个）。
                2. 每个子任务用 mcp__superagent__create_subtask 创建。子任务看不到这里的说明和讨论，所以它的说明要写全：目标、范围、要用的资料（路径、文件 id、链接原样写上）、要交回什么（结论、数据、引用来源）。
                3. 全部创建后，用几句话列出你的拆分计划，然后结束这一轮。不要自己去做子任务的工作，也不要等待它们。
                4. 如果这件事很小、拆开反而更慢，可以不拆，直接完成它并给出完整结果。

                不要停下来等用户确认：遇到需要拍板的地方，按你推荐的方案做，并在计划里写明。

                ## 任务说明
                %s
                """.formatted(limits.maxSubtasks(), limits.maxParallel(), brief == null ? "" : brief);
    }

    @Override
    public String subtask(Task parent, String brief) {
        return """
                你在执行一个子任务，它是复杂任务「%s」拆出来的一部分，和其他子任务同时进行；你的结果会交给主任务汇总。
                - 直接完成它，不要停下来等用户确认：需要拍板时按你推荐的方案做，并在结果里写明你的假设。
                - 最后给出完整的结果（结论、关键数据、来源），不要只写「已完成」——主任务只能看到你最后的回复。
                - 做不到的部分写清楚缺了什么、为什么。

                ## 子任务说明
                %s
                """.formatted(parent.title(), brief == null ? "" : brief);
    }

    @Override
    public String summary(List<ChildResult> results, int round, int canAdd) {
        long done = results.stream().filter(r -> r.task().status() == TaskStatus.DONE).count();
        long failed = results.stream().filter(r -> r.task().status() == TaskStatus.ERROR).count();
        long stopped = results.size() - done - failed;
        int each = Math.min(ONE_RESULT_CHARS, ALL_RESULTS_CHARS / Math.max(1, results.size()));
        StringBuilder sb = new StringBuilder(SUMMARY_MARK).append("第 ").append(round).append(" 轮：你派出的 ")
                .append(results.size()).append(" 个子任务都结束了（完成 ").append(done).append(" 个");
        if (failed > 0) {
            sb.append("，失败 ").append(failed).append(" 个");
        }
        if (stopped > 0) {
            sb.append("，停止 ").append(stopped).append(" 个");
        }
        sb.append("）。下面是它们的结果。\n");
        int n = 1;
        for (ChildResult r : results) {
            sb.append("\n### ").append(n++).append(". ").append(r.task().title()).append("（")
                    .append(state(r.task().status())).append("，id ").append(r.task().id()).append("）\n");
            if (r.task().status() == TaskStatus.ERROR) {
                sb.append("失败原因：").append(r.error() == null || r.error().isBlank() ? "未知" : clip(r.error(), 500)).append('\n');
            }
            if (r.output() != null && !r.output().isBlank()) {
                sb.append(clip(r.output(), each)).append('\n');
            } else if (r.task().status() != TaskStatus.ERROR) {
                sb.append("（没有结果）\n");
            }
        }
        sb.append("\n## 现在\n- 综合这些结果，写出这个复杂任务的最终结论：完整交付，不是摘要；写明哪些部分缺失或不可靠，以及原因。\n");
        if (round < maxRounds() && canAdd > 0 && failed + stopped > 0) {
            sb.append("- 如果失败或停止的子任务对结论很关键，可以用 mcp__superagent__create_subtask 补派（改进说明、避开失败原因；还能补派 ")
                    .append(canAdd).append(" 个），补派后结束这一轮，等它完成后会再交给你汇总。这是第 ").append(round).append('/')
                    .append(maxRounds()).append(" 轮。\n");
        } else {
            sb.append("- 这一轮必须直接写出结论，不能再派子任务。\n");
        }
        sb.append("- 结果被截断时，可以用 mcp__superagent__subtask_output 读某个子任务的全文。\n");
        return sb.toString();
    }

    private static String state(TaskStatus s) {
        return switch (s) {
            case DONE -> "完成";
            case ERROR -> "失败";
            case STOPPED -> "已停止";
            case DELETED -> "已删除";
            default -> "未结束";
        };
    }

    private static String clip(String s, int max) {
        String t = s.strip();
        return t.length() <= max ? t : t.substring(0, max) + "\n…（后面还有 " + (t.length() - max) + " 字，已截断）";
    }
}
