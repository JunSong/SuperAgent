package com.superagent.task.harness.worktype;

import com.superagent.core.chat.AgentType;
import com.superagent.core.chat.Cancellation;
import com.superagent.core.task.Task;
import com.superagent.core.task.TaskSource;
import com.superagent.core.task.TaskStatus;
import com.superagent.plugin.api.HarnessHost;
import com.superagent.plugin.api.HarnessRun;
import com.superagent.plugin.api.HarnessState;
import com.superagent.worktypes.WorkType;
import com.superagent.worktypes.WorkTypes;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A task run by its work type, with a scripted agent: it stops for the user at the confirm step, a document missing a
 * required section goes back to be fixed, a review that fails sends the work back to be rewritten, and the run ends
 * delivered once the review passes.
 */
class WorkTypeHarnessTest {

    private static final String TEXT = """
            ---
            worktype: demo
            deliverable: 一份 Markdown 方案
            deliverables: [md]
            acceptance:
              - 有概述和风险两节
              - 写清楚推荐哪个方案
            steps:
              - key: goal
                name: 确定目标
                do: confirm
                done: 用户确认了目标
              - key: survey
                name: 业界调研
                do: work
                done: 至少 3 个方案
              - key: write
                name: 写方案
                do: write
                sections: [概述, 风险]
                done: 平台核对通过
              - key: review
                name: Review
                do: review
                done: 验收标准全部满足
            ---
            ## 这类工作是什么
            写一份方案。
            ## 确定目标
            问清楚要解决什么问题。
            ## 业界调研
            找三个方案。
            ## 写方案
            按结构写。
            ## Review
            逐条核对。
            """;

    /** Answers each step the way an agent would; the review fails once, then passes. */
    private static class Host implements HarnessHost {
        final List<String> labels = new ArrayList<>();
        final List<String> prompts = new ArrayList<>();
        final List<String> asks = new ArrayList<>();
        final List<String> told = new ArrayList<>();
        String doc;
        int reviews;
        TaskStatus status;
        String output;

        @Override
        public Turn turn(Task task, String prompt, String conversation, boolean first, String label, Cancellation c) {
            labels.add(label);
            prompts.add(prompt);
            return switch (label) {
                case "goal" -> new Turn("目标：降低成本。读者：架构组。", BigDecimal.ZERO, false);
                case "survey" -> new Turn("找到了三个方案：甲、乙、丙。", BigDecimal.ZERO, false);
                case "write" -> {
                    // First draft forgets the risks section; the fix (and the rewrite) has it.
                    doc = doc == null ? "# 方案\n## 1. 概述\n推荐乙。\n" : "# 方案\n## 1. 概述\n推荐乙。\n## 8. 风险\n成本误差。\n";
                    yield new Turn("交付了方案.md", BigDecimal.ZERO, false);
                }
                default -> throw new IllegalStateException(label);
            };
        }

        @Override
        public Turn reviewTurn(Task task, Model model, String prompt, String conversation, String label, Cancellation c) {
            labels.add("review");
            prompts.add(prompt);
            reviews++;
            return new Turn(reviews == 1 ? "1. ✅ 两节都在\n2. ❌ 没写推荐理由\nVERDICT: FAIL"
                    : "1. ✅ 两节都在\n2. ✅ 推荐乙并写了理由\nVERDICT: PASS", BigDecimal.ZERO, false);
        }

        @Override
        public List<Produced> produced(Task task) {
            return doc == null ? List.of() : List.of(new Produced("f1", "方案.md", "text/markdown", doc.length(), doc));
        }

        @Override public Task workIn(Task task, String dir) { return task; }
        @Override public void progress(Task task, int percent) { }
        @Override public void note(Task task, String text) { }
        @Override public void ask(Task task, String text) { asks.add(text); }
        @Override public void tell(Task task, String text) { told.add(text); }
        @Override public void save(Task task, HarnessState state) { }
        @Override public void settle(Task task, TaskStatus s, int progress, String output, String error) {
            status = s;
            this.output = output;
        }
        @Override public Optional<String> connectorToken(String connectorId, String owner) { return Optional.empty(); }
        @Override public List<Path> localRoots() { return List.of(); }
        @Override public Optional<String> connectorSite(String connectorId, String owner) { return Optional.empty(); }
        @Override public Path workRoot() { return Path.of("/tmp"); }
    }

    @Test
    void aRunWaitsForTheGoalFixesWhatThePlatformCatchesRedoesWhatTheReviewFailsAndDelivers() {
        WorkType w = WorkTypes.parse("id", "演示方案", null, "company", false, true, true, TEXT);
        WorkTypeHarness harness = new WorkTypeHarness();
        HarnessState s = WorkTypeHarness.state(w);
        Task task = task();
        Host host = new Host();

        harness.drive(new HarnessRun(host, task, s, null, new Cancellation()));
        // Stops at the confirm step, its answer offered as a button; the agent was told the whole plan first.
        assertThat(host.status).isEqualTo(TaskStatus.NEEDS_CONFIRMATION);
        assertThat(s.waitingOn).isEqualTo("goal");
        assertThat(host.asks.get(0)).contains("降低成本", "回复「确认」");
        assertThat(host.prompts.get(0)).contains("工作类型「演示方案」", "确定目标 → 业界调研 → 写方案 → Review → 交付", "问清楚要解决什么问题");

        harness.drive(new HarnessRun(host, task, s, "确认", new Cancellation()));

        assertThat(host.status).isEqualTo(TaskStatus.DONE);
        // write → the platform's fix → review (fails) → write again → review (passes)
        assertThat(host.labels).containsExactly("goal", "survey", "write", "write", "review", "write", "review");
        assertThat(host.told).anyMatch(t -> t.contains("缺少：风险")).anyMatch(t -> t.contains("评审第 1 轮没通过"));
        assertThat(host.prompts.get(5)).contains("上一轮评审没通过的地方", "没写推荐理由");
        assertThat(host.prompts.get(4)).contains("这类工作的评审要点", "逐条核对");
        assertThat(s.criteria).allMatch(HarnessState.Criterion::met);
        assertThat(s.round).isEqualTo(2);
        assertThat(host.output).contains("方案.md", "通过");
    }

    @Test
    void aRunOnItsOwnDoesNotStopToConfirm() {
        WorkType w = WorkTypes.parse("id", "演示方案", null, "company", false, true, true, TEXT);
        HarnessState s = WorkTypeHarness.state(w);
        Host host = new Host() {
            @Override public boolean onItsOwn(Task task) { return true; }
        };
        new WorkTypeHarness().drive(new HarnessRun(host, task(), s, null, new Cancellation()));
        assertThat(host.status).isEqualTo(TaskStatus.DONE);
        assertThat(host.asks).isEmpty();
    }

    @org.junit.jupiter.api.io.TempDir
    Path tmp;

    @Test
    void theEvidenceIsKeptTheWritingChecksCatchABannedWordAndEachReviewerHasItsOwnView() throws Exception {
        String text = """
                ---
                worktype: research-demo
                deliverables: [md]
                acceptance:
                  - 推荐一个方案
                steps:
                  - key: look
                    name: 摸清情况
                    do: work
                    evidence: true
                  - key: write
                    name: 写报告
                    do: write
                    sections: [[结论, 推荐]]
                    checks: [banned_phrases]
                  - key: review
                    name: Review
                    do: review
                    reviewers: [editor, fact_checker]
                ---
                ## 摸清情况
                读代码。
                ## 写报告
                成文。
                ## Review
                逐条看。
                """;
        WorkType w = WorkTypes.parse("id", "调研演示", null, "company", false, true, true, text);
        WorkTypeHarness harness = new WorkTypeHarness();
        // The plugins' checks and perspectives, as the writing plugin brings them: one check, two reviewers.
        harness.setCheckProviders(List.of(new com.superagent.plugin.api.CheckProvider() {
            @Override public java.util.Map<String, String> checks() { return java.util.Map.of("banned_phrases", "禁用词"); }
            @Override public List<HarnessState.PlatformCheck> run(java.util.Set<String> names, com.superagent.plugin.api.CheckInput in) {
                long hits = java.util.stream.Stream.of("赋能", "值得注意的是", "综上所述").filter(in.document()::contains).count();
                return List.of(new HarnessState.PlatformCheck("禁用词", hits < 2, hits + " 处禁用词"));
            }
        }));
        harness.setReviewerProviders(List.of(() -> List.of(
                new com.superagent.plugin.api.Reviewer("editor", "编辑", "编辑：结构顺不顺", false, false),
                new com.superagent.plugin.api.Reviewer("fact_checker", "事实核查", "事实核查：数字有没有出处", true, false))));
        HarnessState s = WorkTypeHarness.state(w);
        java.nio.file.Files.createDirectories(tmp.resolve("notes"));
        Task task = task().withWorkspaceDir(tmp.toString());
        List<String> reviewPrompts = new ArrayList<>();
        Host host = new Host() {
            @Override
            public Turn turn(Task t, String prompt, String conversation, boolean first, String label, Cancellation c) {
                labels.add(label);
                prompts.add(prompt);
                try {
                    if (label.equals("look")) {
                        java.nio.file.Files.writeString(tmp.resolve("notes/证据.md"),
                                "### E1 | 代码 | src/Cache.java:10\n看到什么：缓存 60 秒。\n");
                        return new Turn("记了 1 条证据。", BigDecimal.ZERO, false);
                    }
                } catch (java.io.IOException e) {
                    throw new java.io.UncheckedIOException(e);
                }
                // The first draft is thick with banned phrases (one alone only warns); the fix has none.
                doc = doc == null ? "# 报告\n## 结论\n推荐甲，全方位赋能业务。值得注意的是，缓存很快。综上所述，选甲。\n" : "# 报告\n## 结论\n推荐甲：缓存 60 秒，命中后 1 毫秒返回。\n";
                return new Turn("交付了报告.md", BigDecimal.ZERO, false);
            }

            @Override
            public Turn reviewTurn(Task t, Model model, String prompt, String conversation, String label, Cancellation c) {
                reviewPrompts.add(prompt);
                return new Turn("1. ✅ 推荐了甲\nVERDICT: PASS", BigDecimal.ZERO, false);
            }
        };

        harness.drive(new HarnessRun(host, task, s, null, new Cancellation()));

        assertThat(host.status).isEqualTo(TaskStatus.DONE);
        assertThat(host.prompts.get(0)).contains("notes/证据.md", "### E编号");
        assertThat(s.steps.get(0).note).startsWith("1 条证据");
        assertThat(host.labels).containsExactly("look", "write", "write"); // the banned word sent it back once
        assertThat(host.told).anyMatch(m -> m.contains("禁用"));
        assertThat(reviewPrompts).hasSize(2);
        assertThat(reviewPrompts.get(0)).contains("你这次的角度：编辑").doesNotContain("作者的笔记和证据");
        assertThat(reviewPrompts.get(1)).contains("你这次的角度：事实核查", "作者的笔记和证据", "缓存 60 秒");
        assertThat(s.checks.get(s.checks.size() - 1).checker()).contains("编辑", "事实核查");
    }

    private static Task task() {
        Instant now = Instant.now();
        return new Task("t-wt-1", "成本方案", "写一份成本优化方案", TaskSource.WEB_CHAT, null, null, "worktype", TaskStatus.RUNNING, 0,
                BigDecimal.ZERO, null, AgentType.CLAUDE, null, "tester", null, now, now, null, now, null);
    }
}
