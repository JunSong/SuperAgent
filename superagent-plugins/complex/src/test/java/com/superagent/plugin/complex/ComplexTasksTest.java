package com.superagent.plugin.complex;

import com.superagent.core.chat.AgentType;
import com.superagent.core.task.Task;
import com.superagent.core.task.TaskSource;
import com.superagent.core.task.TaskStatus;
import com.superagent.plugin.api.SubtaskKind;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** What a complex task and its subtasks are told, and its limits from the company's settings. */
class ComplexTasksTest {

    private final ComplexTasks complex = new ComplexTasks();

    private static Task task(String id, String title, TaskStatus status) {
        Instant now = Instant.now();
        return new Task(id, title, "说明", TaskSource.WEB_CHAT, null, null, "complex", status, 0, BigDecimal.ZERO, null,
                AgentType.CLAUDE, null, "ada", null, now, now, null, now, null);
    }

    @Test
    void itPlansWithinItsLimitsAndTellsEachSubtaskItIsOnePart() {
        Map<String, String> settings = Map.of("max-subtasks", "4", "max-parallel", "2");
        SubtaskKind.Limits limits = complex.limits(settings::get);
        assertThat(limits).isEqualTo(new SubtaskKind.Limits(4, 2));
        assertThat(complex.limits(k -> null)).isEqualTo(new SubtaskKind.Limits(10, 5)); // the defaults
        assertThat(complex.plan("调研五家公司", limits)).contains("## 这一轮：拆分", "最多 4 个，同时运行 2 个", "调研五家公司");
        assertThat(complex.subtask(task("p", "五家公司对比", TaskStatus.RUNNING), "调研 AMD")).contains("「五家公司对比」", "调研 AMD");
    }

    @Test
    void theSummaryCountsWhatFinishedOffersARetryForWhatFailedAndTheLastRoundMustConclude() {
        List<SubtaskKind.ChildResult> results = List.of(
                new SubtaskKind.ChildResult(task("a", "好的一块", TaskStatus.DONE), "查到了", null),
                new SubtaskKind.ChildResult(task("b", "坏的一块", TaskStatus.ERROR), null, "超时"));
        String first = complex.summary(results, 1, 8);
        assertThat(first).startsWith(ComplexTasks.SUMMARY_MARK).contains("2 个子任务都结束了（完成 1 个，失败 1 个）", "失败原因：超时",
                "查到了", "可以用 mcp__superagent__create_subtask 补派", "还能补派 8 个", "第 1/3 轮");
        assertThat(complex.isSummary(first)).isTrue();
        assertThat(complex.summary(results, 3, 8)).contains("这一轮必须直接写出结论").doesNotContain("补派（");
        assertThat(complex.isSummary("用户的话")).isFalse();
    }
}
