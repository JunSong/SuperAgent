package com.superagent.task.plugin;

import com.superagent.core.task.Task;
import com.superagent.plugin.api.SettingSpec;
import com.superagent.plugin.api.SubtaskKind;

import java.util.List;
import java.util.function.Function;

/**
 * A plugin kind that splits its work, for the core's tests of the subtask mechanics: stored as "complex", told to
 * split in a turn marked 「## 这一轮：拆分」, handed its subtasks' results in one starting with {@link #MARK}.
 */
public class DemoSplit implements SubtaskKind {

    public static final String MARK = "【子任务汇总】";

    @Override public String kind() { return "complex"; }
    @Override public String label() { return "复杂"; }
    @Override public String description() { return "complex = 拆成子任务并行，再汇总"; }
    @Override public List<SettingSpec> settings() {
        return List.of(SettingSpec.integer("max-subtasks", "最多子任务", "", 10, 1, 50),
                SettingSpec.integer("max-parallel", "同时运行", "", 5, 1, 20));
    }

    @Override
    public Limits limits(Function<String, String> setting) {
        String subtasks = setting.apply("max-subtasks"), parallel = setting.apply("max-parallel");
        return new Limits(subtasks == null ? 10 : Integer.parseInt(subtasks), parallel == null ? 5 : Integer.parseInt(parallel));
    }

    @Override
    public String plan(String brief, Limits limits) {
        return "## 这一轮：拆分\n最多 " + limits.maxSubtasks() + " 个，同时 " + limits.maxParallel() + " 个。\n\n## 任务说明\n" + brief;
    }

    @Override
    public String subtask(Task parent, String brief) {
        return "你在执行「" + parent.title() + "」的子任务。\n" + brief;
    }

    @Override
    public String summary(List<ChildResult> results, int round, int canAdd) {
        StringBuilder sb = new StringBuilder(MARK).append("第 ").append(round).append(" 轮，").append(results.size()).append(" 个子任务：\n");
        results.forEach(r -> sb.append("- ").append(r.task().title()).append("：").append(r.task().status())
                .append(r.output() == null ? "" : " " + r.output()).append(r.error() == null ? "" : " 失败原因：" + r.error()).append('\n'));
        return sb.append(canAdd > 0 ? "还能补派 " + canAdd + " 个。" : "这一轮必须直接写出结论。").toString();
    }

    @Override
    public boolean isSummary(String message) {
        return message != null && message.startsWith(MARK);
    }
}
