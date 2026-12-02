package com.superagent.task.plugin;

import com.superagent.core.task.Task;
import com.superagent.plugin.api.HarnessHost;
import com.superagent.plugin.api.HarnessRun;
import com.superagent.plugin.api.HarnessState;
import com.superagent.plugin.api.SettingSpec;
import com.superagent.plugin.api.TaskHarness;
import com.superagent.plugin.api.TaskParams;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * A plugin the core knows nothing about, for its tests: claims a task that names a repository, refuses "bad" before
 * creation, keeps its own state, asks the user once, then finishes with what its setting says.
 */
public class DemoFlow implements TaskHarness {

    public static class DemoState extends HarnessState {
        public String where;
        public int asked;
    }

    @Override public String kind() { return "demo"; }
    @Override public String label() { return "演示"; }
    @Override public String description() { return "demo = 演示用的插件任务"; }
    @Override public boolean claims(TaskParams p) { return p.repo() != null; }
    @Override public boolean writesForPeople() { return false; }
    @Override public Class<? extends HarnessState> stateType() { return DemoState.class; }
    @Override public List<SettingSpec> settings() {
        return List.of(SettingSpec.integer("rounds", "轮数", "演示", 2, 1, 5));
    }
    @Override public Map<String, Object> view(HarnessState s) { return Map.of("where", String.valueOf(((DemoState) s).where)); }
    @Override public String part(HarnessState s, String name, String arg) { return "diff".equals(name) ? "diff of " + arg : null; }

    @Override
    public void precheck(TaskParams params, String owner, HarnessHost host) {
        if ("bad".equals(params.repo())) {
            throw new IllegalArgumentException("没有这个仓库：bad");
        }
    }

    @Override
    public HarnessState start(Task task, String delivery) {
        DemoState s = new DemoState();
        s.harness = kind();
        s.steps = new ArrayList<>(List.of(new HarnessState.Step("ask", "确认"), new HarnessState.Step("work", "做")));
        s.where = task.repo();
        return s;
    }

    @Override
    public void drive(HarnessRun run) {
        DemoState s = (DemoState) run.state();
        HarnessState.Step ask = s.step("ask");
        if (ask.status != HarnessState.Status.DONE) {
            if (run.reply() == null) {
                s.asked++;
                run.waitFor(ask, "继续吗？");
                return;
            }
            run.done(ask, "用户说：" + run.reply());
        }
        run.done(s.step("work"), "做了");
        run.finish("完成，轮数 " + run.host().setting("demo", "rounds"));
    }
}
