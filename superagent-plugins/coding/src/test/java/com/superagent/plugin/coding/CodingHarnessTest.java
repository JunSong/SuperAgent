package com.superagent.plugin.coding;

import com.superagent.core.chat.AgentType;
import com.superagent.core.chat.Cancellation;
import com.superagent.core.task.MergeState;
import com.superagent.core.task.Task;
import com.superagent.core.task.TaskModelChoice;
import com.superagent.core.task.TaskSource;
import com.superagent.core.task.TaskStatus;
import com.superagent.plugin.api.HarnessHost;
import com.superagent.plugin.api.HarnessRun;
import com.superagent.plugin.api.HarnessState;
import com.superagent.plugin.api.SettingSpec;
import com.superagent.plugin.api.TaskParams;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.ResourceLockTarget;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The coding flow on a real git repository with a scripted agent: it works in its own worktree, the platform's checks
 * (not the agent's word) decide whether it passed, a failing check goes back for a fix, and the result is squash-merged
 * into the branch it started from, one commit per task even when several tasks share that branch.
 */
// Merges go through MergeGuard, which MergeRecoveryTest counts: never alongside it. The lock is a shared one on each
// test, not on the class (a class-level lock would run these tests one at a time).
@ResourceLock(value = MergeRecoveryTest.MERGES, mode = ResourceAccessMode.READ, target = ResourceLockTarget.CHILDREN)
class CodingHarnessTest {

    @TempDir
    Path tmp;

    /** One turn as the agent got it. {@code model}: what a review ran on (null: the task's own). */
    record Call(String label, String conversation, boolean first, String model, String prompt) {
    }

    /**
     * A scripted agent: writes files into the task's directory the way a real one would, and answers each step; the
     * reviewer's answers come from a queue (a pass once they run out).
     */
    private final class Host implements HarnessHost {
        static final String REVIEW_PASS = "## 问题\n无\n## 结论\nVERDICT: PASS";
        static final String REVIEW_FAIL = "## 问题\n- [major] 合并把一方的功能丢了（shared.txt）\n## 结论\nVERDICT: FAIL";
        final List<String> asks = new ArrayList<>();
        final List<String> told = new ArrayList<>();
        final List<Call> calls = new ArrayList<>();
        final List<TaskModelChoice> recorded = new ArrayList<>();
        final java.util.ArrayDeque<String> reviews = new java.util.ArrayDeque<>();
        final java.util.ArrayDeque<String> fixReplies = new java.util.ArrayDeque<>();
        final java.util.ArrayDeque<String> resolveReviews = new java.util.ArrayDeque<>();
        /** What the developer says at the delivery stop, ending with its ACTION line (then: merge into main). */
        final java.util.ArrayDeque<String> deliveryReplies = new java.util.ArrayDeque<>();
        /** How the developer resolves conflicts, one per go (then: both sides kept). */
        final java.util.ArrayDeque<java.util.function.Function<Path, String>> resolves = new java.util.ArrayDeque<>();
        final List<Boolean> repeats = new ArrayList<>();
        final List<String> notes = new ArrayList<>(); // what the run log was told
        int specFailures; // spec turns that throw failMessage
        int unusableSpecs; // spec turns that answer without checkable criteria or commands
        String failMessage = "API Error: 400 invalid_request_error: Invalid signature in thinking block";
        int idleDevelops; // develop turns that change nothing
        int idleFixes; // verify fix turns that change nothing
        int misplacedFixes; // verify fix turns that put the file somewhere else: a failure that differs from the last
        final String file;
        /** Other files the first develop turn writes, path → content. */
        final Map<String, String> developFiles = new java.util.HashMap<>();
        String spec; // the spec it answers with (a test may replace it)
        TaskStatus status;
        String output;
        String error;
        boolean noLocalMachine; // as the shared Workers: no machine holds a local repository
        Boolean escalated; // what the last settle said about moving to a stronger model
        String developText; // what the first develop turn answers (a small change's plan opens it)
        int developTurns;
        boolean denyDevelop; // develop turns report a permission denial
        long developContext; // the context the develop turns report having read
        boolean scribble; // the first review edits files, as a reviewer mustn't
        boolean budgetHit; // the next review turn reports it ran out of its tool-call budget
        final List<Integer> reviewBudgets = new ArrayList<>(); // the budget each review turn was given
        String reviewerModel;
        HarnessHost.Model checker;
        BigDecimal spent = BigDecimal.ZERO;
        ReviewLoop.Limits limits = new ReviewLoop.Limits(CodingHarness.REVIEW_ROUNDS_DEFAULT,
                CodingHarness.REVIEW_SPEND_DEFAULT);
        boolean defaultSettings; // the company stored neither setting: the harness's own defaults apply
        List<Path> roots = List.of();
        CodingState saved;

        Host(String file) {
            this.file = file;
            this.spec = """
                    ## 目标
                    加一个 %s。

                    ## 不做
                    无

                    ## 验收标准
                    1. %s 存在
                    2. 内容是 hi

                    ## 验证命令
                    ```
                    test -f %s
                    grep -q hi %s
                    ```

                    ## 实现思路
                    新建文件。
                    """.formatted(file, file, file, file);
        }

        @Override
        public Turn turn(Task task, String prompt, String conversation, boolean first, String label, Cancellation c) {
            calls.add(new Call(label, conversation, first, null, prompt));
            lastPrompt = prompt;
            return answer(task, label);
        }

        /** The cheaper model the platform offers for the spec; null: none (the task's own model). */
        HarnessHost.Model planner;
        /** The agent hands its spec and delivery note in with the tools, replying only that it did. */
        boolean submits;
        final Map<String, String> handedIn = new java.util.HashMap<>();

        @Override
        public Map<String, String> notes(Task task) {
            return Map.copyOf(handedIn);
        }

        @Override
        public HarnessHost.Model plannerModel(Task task) {
            return planner;
        }

        @Override
        public Turn turnOn(Task task, HarnessHost.Model model, String prompt, String conversation, String label, Cancellation c) {
            calls.add(new Call(label, conversation, true, model == null ? null : model.model(), prompt));
            return answer(task, label);
        }

        String lastPrompt;

        @Override
        public Turn turnOn(Task task, HarnessHost.Model model, String prompt, String conversation, boolean first,
                           String label, Cancellation c) {
            calls.add(new Call(label, conversation, first, model == null ? null : model.model(), prompt));
            lastPrompt = prompt;
            Turn t = answer(task, label);
            return CodingHarness.DEVELOP.equals(label) && (denyDevelop || developContext > 0)
                    ? new Turn(t.text(), t.cost(), false, false, denyDevelop, developContext) : t;
        }

        @Override
        public Turn turnOn(Task task, HarnessHost.Model model, String prompt, String conversation, boolean first,
                           String label, int maxTools, Cancellation c) {
            calls.add(new Call(label, conversation, first, model == null ? null : model.model(), prompt));
            lastPrompt = prompt;
            workBudgets.computeIfAbsent(label, k -> new ArrayList<>()).add(maxTools);
            Turn t = answer(task, label);
            if (CodingHarness.DEVELOP.equals(label) && (denyDevelop || developContext > 0)) {
                return new Turn(t.text(), t.cost(), false, false, denyDevelop, developContext);
            }
            if (CodingHarness.VERIFY.equals(label) && denyFix) {
                denyFix = false; // one turn only
                return new Turn(t.text(), t.cost(), false, false, true);
            }
            if (CodingHarness.RESOLVE.equals(label) && denyResolve) {
                denyResolve = false;
                return new Turn(t.text(), t.cost(), false, false, true);
            }
            return t;
        }

        final java.util.Map<String, List<Integer>> workBudgets = new java.util.HashMap<>();
        boolean denyFix; // the next verify fix turn reports a write permission denial
        boolean denyResolve; // the next resolve turn reports a write permission denial

        @Override
        public Turn readOnlyOn(Task task, HarnessHost.Model model, String prompt, String conversation, boolean first,
                               String label, Cancellation c) {
            return readOnlyOn(task, model, prompt, conversation, first, label, 0, c);
        }

        @Override
        public Turn readOnlyOn(Task task, HarnessHost.Model model, String prompt, String conversation, boolean first,
                               String label, int maxTools, Cancellation c) {
            calls.add(new Call(label, conversation, first, model == null ? null : model.model(), prompt));
            readOnlyBudgets.computeIfAbsent(label, k -> new ArrayList<>()).add(maxTools);
            boolean cut = specBudgetHit;
            specBudgetHit = false; // one turn only: the conclude turn answers normally
            Turn t = answer(task, label);
            return cut ? new Turn(t.text(), t.cost(), false, true) : t;
        }

        final java.util.Map<String, List<Integer>> readOnlyBudgets = new java.util.HashMap<>();
        boolean specBudgetHit; // the next spec turn reports it ran to its tool-call valve

        /** The cheaper model the first fix round runs on; null: the task's own. */
        HarnessHost.Model fixer;

        @Override
        public HarnessHost.Model fixerModel(Task task) {
            return fixer;
        }

        @Override
        public Turn reviewTurn(Task task, Model model, String prompt, String conversation, String label, int maxTools,
                               Cancellation c) {
            calls.add(new Call(label, conversation, true, model == null ? null : model.model(), prompt));
            reviewBudgets.add(maxTools);
            boolean cut = budgetHit;
            budgetHit = false; // one turn only: the retry after it answers normally
            Turn t = answer(task, label);
            return cut ? new Turn(t.text(), t.cost(), t.cancelled(), true) : t;
        }

        private int flowSeq;

        /** The agent's stand-in: what it would call the coding_* tools with, from the user's message. */
        private void agentFlow(String prompt) {
            if (prompt == null) {
                return;
            }
            int at = prompt.indexOf("用户的回复：\n");
            if (at < 0) {
                return;
            }
            String reply = prompt.substring(at + "用户的回复：\n".length()).split("\n", 2)[0].strip();
            if (reply.contains("先别") || reply.contains("不要合并") || reply.contains("不要继续") || reply.contains("为什么")
                    || reply.contains("等我看一下") || reply.equals("改动里有什么")) {
                return; // no tool call: the step stays waiting
            }
            if (reply.contains("直接交付") || reply.contains("不用验证和审查")) {
                flow(CodingFlowMcpTools.DELIVER_NOTE, "");
                return;
            }
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("合并到\\s*([^\\s，,。]+)").matcher(reply);
            if (m.find()) {
                flow(CodingFlowMcpTools.DELIVER_NOTE, "\"target\":\"" + m.group(1) + "\"");
                return;
            }
            if (reply.equals("确认规格") || reply.equals("确认") || reply.equals("继续") || reply.equals("好的，继续")) {
                flow(CodingFlowMcpTools.CONTINUE_NOTE, "");
                return;
            }
            flow(CodingFlowMcpTools.CONTINUE_NOTE, "\"hint\":" + com.fasterxml.jackson.databind.node.TextNode.valueOf(reply));
        }

        private void flow(String note, String fields) {
            handedIn.put(note, "{\"at\":" + (++flowSeq) + (fields.isEmpty() ? "" : "," + fields) + "}");
        }

        private Turn answer(Task task, String label) {
            Path dir = task.workspaceDir() == null ? null : Path.of(task.workspaceDir());
            try {
                switch (label) {
                    case CodingHarness.SPEC -> {
                        if (specFailures-- > 0) {
                            throw new IllegalStateException(failMessage);
                        }
                        if (unusableSpecs > 0) { // the model wrote a spec with no checkable criteria or commands
                            unusableSpecs--;
                            return new Turn("## 目标\n先把这件事做了。", BigDecimal.ZERO, false);
                        }
                        if (submits) {
                            handedIn.put(CodingSubmitMcpTools.SPEC_NOTE, spec);
                            return new Turn("规格已交。", BigDecimal.ZERO, false);
                        }
                        return new Turn(spec, BigDecimal.ZERO, false);
                    }
                    case CodingHarness.DEVELOP -> {
                        if (idleDevelops > 0) {
                            idleDevelops = Math.max(0, idleDevelops - 1);
                            return new Turn("看了一下，没什么要改的", BigDecimal.ZERO, false);
                        }
                        developTurns++;
                        if (developTurns == 1) {
                            Path target = dir.resolve(file);
                            if (target.getParent() != null) {
                                Files.createDirectories(target.getParent());
                            }
                            Files.writeString(target, "hello\n"); // wrong at first: the check must catch it
                            for (Map.Entry<String, String> e : developFiles.entrySet()) {
                                Path other = dir.resolve(e.getKey());
                                if (other.getParent() != null) {
                                    Files.createDirectories(other.getParent());
                                }
                                Files.writeString(other, e.getValue());
                            }
                            if (submits) {
                                handedIn.put(CodingSubmitMcpTools.DELIVERY_NOTE, "- " + file + " — 新建");
                                return new Turn("交付说明已交。", BigDecimal.ZERO, false);
                            }
                            return new Turn(developText != null ? developText : "新建了 " + file + "，自己跑过了，都通过。",
                                    BigDecimal.ZERO, false);
                        }
                        Files.writeString(dir.resolve("fix-" + developTurns + ".txt"), "fixed\n");
                        String reply = fixReplies.isEmpty() ? "问题都修了" : fixReplies.poll();
                        return new Turn(reply, BigDecimal.ZERO, false);
                    }
                    case CodingHarness.VERIFY -> {
                        if (idleFixes > 0) { // a fix round that leaves the failure exactly as it was
                            idleFixes--;
                            return new Turn("看了一下，没找到原因", BigDecimal.ZERO, false);
                        }
                        if (misplacedFixes > 0) { // wrote the content, but to the wrong path: the failure moves
                            misplacedFixes--;
                            Files.deleteIfExists(dir.resolve(file));
                            Files.writeString(dir.resolve(file + ".bak"), "hi\n");
                            return new Turn("改了一下", BigDecimal.ZERO, false);
                        }
                        Files.writeString(dir.resolve(file), "hi\n");
                        return new Turn("把内容改成了 hi", BigDecimal.ZERO, false);
                    }
                    case CodingHarness.REVIEW -> {
                        if (scribble) {
                            scribble = false;
                            Files.writeString(dir.resolve(file), "reviewer was here\n");
                            Files.writeString(dir.resolve("notes.md"), "scratch\n");
                        }
                        return new Turn(reviews.isEmpty() ? REVIEW_PASS : reviews.poll(), BigDecimal.ZERO, false);
                    }
                    case CodingHarness.RESOLVE -> {
                        java.util.function.Function<Path, String> how = resolves.isEmpty() ? CodingHarnessTest::keepBoth : resolves.poll();
                        return new Turn(how.apply(dir), BigDecimal.ZERO, false);
                    }
                    case CodingHarness.RESOLVE_REVIEW -> {
                        return new Turn(resolveReviews.isEmpty() ? REVIEW_PASS : resolveReviews.poll(), BigDecimal.ZERO, false);
                    }
                    case CodingHarness.REPLY -> {
                        agentFlow(lastPrompt);
                        String said = deliveryReplies.isEmpty() ? "好的，按你说的来。" : deliveryReplies.poll();
                        return new Turn(said, BigDecimal.ZERO, false);
                    }
                    default -> {
                        throw new IllegalStateException("unexpected turn " + label);
                    }
                }
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
        }

        @Override
        public Optional<TaskModelChoice> reviewer(Task task) {
            return Optional.ofNullable(reviewerModel).map(m -> new TaskModelChoice(task.id(), 0, TaskModelChoice.BY_REVIEWER,
                    null, null, m, "codex", null, "- " + m, "其他厂商里最强的 " + m, Instant.now()));
        }

        List<Call> calls(String label) {
            return calls.stream().filter(x -> x.label().equals(label)).toList();
        }

        @Override public void recordChoice(TaskModelChoice choice) { recorded.add(choice); }
        @Override public Optional<HarnessHost.Model> checkerModel(Task task) { return Optional.ofNullable(checker); }
        @Override public BigDecimal spend(Task task) { return spent; }
        @Override public Task workIn(Task task, String dir) { return task.withWorkspaceDir(dir); }
        @Override public void progress(Task task, int percent) { }
        @Override public void note(Task task, String text) { notes.add(text); }
        @Override public void ask(Task task, String text) { asks.add(text); }
        @Override public void tell(Task task, String text) { told.add(text); }
        @Override public void save(Task task, HarnessState state) { saved = (CodingState) state; }
        @Override public void settle(Task task, TaskStatus s, int progress, String output, String error) {
            status = s;
            this.output = output;
            this.error = error;
        }
        @Override public void settle(Task task, TaskStatus s, int progress, String output, String error, boolean repeated) {
            repeats.add(repeated);
            settle(task, s, progress, output, error);
        }
        @Override public void settle(Task task, TaskStatus s, int progress, String output, String error, boolean repeated,
                                     boolean escalate) {
            escalated = escalate;
            settle(task, s, progress, output, error, repeated);
        }
        @Override public Optional<String> connectorToken(String connectorId, String owner) { return Optional.empty(); }
        @Override public Optional<String> connectorSite(String connectorId, String owner) { return Optional.empty(); }
        List<String> projectRepos; // null: the task is in no project
        @Override public List<String> projectRepos(Task task) { return projectRepos; }
        String mergeRole; // the repository's merge policy (null: it asks no one)
        @Override public String mergeRole(Task task, String repo) { return mergeRole; }
        String requirement; // what the linked requirement says, when the test gives one
        @Override public String requirement(Task task) { return requirement; }
        /** A machine holding the test's repositories (the shared Workers hold none; an employee's own computer will). */
        @Override public CodeMachine codeMachine(Task task, String localPath) {
            if (noLocalMachine && localPath != null) {
                throw new IllegalArgumentException("本机仓库要等「我的电脑」上线后才能用");
            }
            return new CodeMachine(null, workRoot().toString(), roots.isEmpty() ? List.of(tmp.resolve("project")) : roots);
        }
        @Override public String setting(String kind, String key) {
            if (defaultSettings) {
                return null;
            }
            return switch (key) {
                case CodingHarness.REVIEW_MAX_ROUNDS -> String.valueOf(limits.maxRounds());
                case CodingHarness.REVIEW_MAX_SPEND -> String.valueOf(limits.maxSpend());
                default -> null;
            };
        }
        boolean proxy;
        final List<java.util.Map<String, Object>> proxyFacts = new ArrayList<>();
        @Override public boolean proxyConfirm(Task task, com.superagent.core.proxyconfirm.ConfirmType type, java.util.Map<String, Object> facts) {
            proxyFacts.add(facts);
            return proxy;
        }
        @Override public Path workRoot() { return tmp.resolve("work"); }
    }

    @Test
    void aDevelopTurnThatWasDeniedWritingStopsForThePersonAndAnUnwritableWorkspaceNeverStartsOne() throws Exception {
        CodingHarness harness = new CodingHarness(60);
        Path repo = repo();
        Task task = task("t-0301-aaaa", repo, "加 d.txt");
        Host host = new Host("d.txt");
        host.denyDevelop = true;
        CodingState s = harness.start(task, (String) null);
        harness.drive(new HarnessRun(host, task, s, null, new Cancellation()));
        harness.drive(new HarnessRun(host, task.withWorkspaceDir(s.dir), s, "确认规格", new Cancellation()));
        assertThat(host.status).isEqualTo(TaskStatus.NEEDS_CONFIRMATION);
        assertThat(s.waitingOn).isEqualTo(CodingHarness.DEVELOP);
        assertThat(host.asks).last().asString().contains("权限拒绝", "回复「继续」");
        assertThat(host.calls(CodingHarness.DEVELOP)).hasSize(1); // no conclude turn

        // Once writes work again, replying carries on in the same conversation and the task finishes.
        host.denyDevelop = false;
        harness.drive(new HarnessRun(host, task.withWorkspaceDir(s.dir), s, "继续", new Cancellation()));
        assertThat(host.status).isEqualTo(TaskStatus.DONE);

        // The probe fails before any model call: the workspace directory is gone.
        Host other = new Host("e.txt");
        Task second = task("t-0302-aaaa", repo, "加 e.txt");
        CodingState s2 = harness.start(second, (String) null);
        harness.drive(new HarnessRun(other, second, s2, null, new Cancellation()));
        assertThat(new Workspace(null).probeWrite(s2)).isNull();
        s2.dir = Files.createTempFile("not-a-dir", ".txt").toString(); // a file: nothing can be written inside
        assertThat(new Workspace(null).probeWrite(s2)).isNotNull();
    }

    @Test
    void aDevelopConversationThatReadAHugeContextKeepsGoingInsteadOfStartingOver() throws Exception {
        CodingHarness harness = new CodingHarness(60);
        Task task = task("t-0303-aaaa", repo(), "加 c.txt");
        Host host = new Host("c.txt");
        host.developContext = CodingHarness.DEVELOP_SOFT_TOKENS * 2; // well past what the prompt asks it to spend
        host.idleDevelops = 1; // the first turn changes nothing: the step stops for the person, no ERROR retry
        CodingState s = harness.start(task, (String) null);
        harness.drive(new HarnessRun(host, task, s, null, new Cancellation()));
        harness.drive(new HarnessRun(host, task.withWorkspaceDir(s.dir), s, "确认规格", new Cancellation()));
        assertThat(host.status).isEqualTo(TaskStatus.NEEDS_CONFIRMATION);
        harness.drive(new HarnessRun(host, task.withWorkspaceDir(s.dir), s, "请新建 c.txt，内容写 hi", new Cancellation()));
        List<Call> develops = host.calls(CodingHarness.DEVELOP);
        assertThat(s.developContext).isGreaterThan(CodingHarness.DEVELOP_SOFT_TOKENS);
        assertThat(develops.get(1).first()).isFalse();
        assertThat(develops.get(1).conversation()).isEqualTo(develops.get(0).conversation());
    }

    @Test
    void aSpecTheUsersRulesConfirmGoesOnWithoutAskingAndOtherwiseWaits() throws Exception {
        Path repo = repo();
        CodingHarness harness = new CodingHarness(60);
        Task task = task("t-0002-bbbb", repo, "加 hello.txt");
        Host host = new Host("hello.txt");
        host.proxy = true;
        CodingState s = harness.start(task, (String) null);
        harness.drive(new HarnessRun(host, task, s, null, new Cancellation()));

        assertThat(host.proxyFacts).first().satisfies(f -> assertThat(f).containsEntry("criteria", 2).containsEntry("commands", 2)
                .containsKey("prdAligned"));
        assertThat(s.specApproved).isTrue();
        assertThat(host.asks).isEmpty();
        assertThat(s.waitingOn).isNotEqualTo(CodingHarness.SPEC);
    }

    @Test
    void aSpecThatKeepsFailingItsFormatIsRetriedTwiceThenAskedOfThePerson() throws Exception {
        Path repo = repo();
        CodingHarness harness = new CodingHarness(60);
        Task task = task("t-0221-aaaa", repo, "加 v.txt");
        Host host = new Host("v.txt");
        host.unusableSpecs = 10; // every spec the model writes lacks the two sections
        CodingState s = harness.start(task, (String) null);
        harness.drive(new HarnessRun(host, task, s, null, new Cancellation()));
        assertThat(host.calls(CodingHarness.SPEC)).hasSize(2); // one go + one format retry
        // The retry continues the same conversation instead of starting empty and losing the draft.
        assertThat(host.calls(CodingHarness.SPEC).get(1).conversation())
                .isEqualTo(host.calls(CodingHarness.SPEC).get(0).conversation());
        assertThat(host.calls(CodingHarness.SPEC).get(1).first()).isFalse();
        assertThat(host.calls(CodingHarness.SPEC).get(1).prompt()).contains("## 任务", "## 目标", "加 v.txt");
        assertThat(host.status).isEqualTo(TaskStatus.NEEDS_CONFIRMATION);

        // A bare "go ahead" adds nothing: it is not passed on as a revision, and one more entry is allowed.
        harness.drive(new HarnessRun(host, task.withWorkspaceDir(s.dir), s, "继续", new Cancellation()));
        assertThat(host.calls(CodingHarness.SPEC)).hasSize(4);
        assertThat(host.calls(CodingHarness.SPEC).get(2).prompt()).doesNotContain("用户看了上一版规格后的意见");

        // Twice is the cap: after that the platform stops rewriting and asks for the sections.
        harness.drive(new HarnessRun(host, task.withWorkspaceDir(s.dir), s, "继续", new Cancellation()));
        assertThat(host.calls(CodingHarness.SPEC)).hasSize(4); // no third entry
        assertThat(host.asks).last().asString().contains("不再自动重写");
    }

    @Test
    void aFailedVerifyIsFixedByTheCheaperFixerModelThenTheTaskOwn() throws Exception {
        Path repo = repo();
        CodingHarness harness = new CodingHarness(60);
        Task task = task("t-0221-aaaa", repo, "加 v.txt");
        Host host = new Host("v.txt");
        host.fixer = new HarnessHost.Model("kimi-k3", "kimi");
        // One command whose failure says a different thing each round (the file there but wrong, then gone), so two
        // fix rounds are distinguishable rather than looking unchanged.
        host.spec = """
                ## 目标
                加一个 v.txt。

                ## 不做
                无

                ## 验收标准
                1. v.txt 存在
                2. 内容是 hi

                ## 验证命令
                ```
                if [ ! -f v.txt ]; then echo missing file; exit 1; fi; grep -q '^hi$' v.txt || { echo wrong content; exit 1; }
                ```

                ## 实现思路
                新建文件。
                """;
        host.misplacedFixes = 1; // the cheaper model's fix lands in the wrong place: a different failure next round
        CodingState s = harness.start(task, (String) null);
        harness.drive(new HarnessRun(host, task, s, null, new Cancellation()));
        harness.drive(new HarnessRun(host, task.withWorkspaceDir(s.dir), s, "确认规格", new Cancellation()));

        List<Call> fixes = host.calls(CodingHarness.VERIFY);
        assertThat(fixes).hasSize(2); // a different failure, so a second fix round is worth it
        assertThat(fixes.get(0).model()).isEqualTo("kimi-k3"); // a failing command says where to look: the cheaper model
        assertThat(fixes.get(0).first()).isTrue();
        assertThat(fixes.get(1).model()).isNull(); // still not fixed: back to the task's own, same conversation
        assertThat(fixes.get(1).conversation()).isEqualTo(fixes.get(0).conversation());
        assertThat(fixes.get(1).first()).isFalse();
        // The fix conversation never saw the develop step: it opens with what the task is and what changed.
        assertThat(fixes.get(0).prompt()).contains("v.txt").contains("验收标准");
    }

    @Test
    void aFixRoundHasAToolBudgetAndAPermissionDenialStopsForThePerson() throws Exception {
        Path repo = repo();
        CodingHarness harness = new CodingHarness(60);
        Task task = task("t-0305-aaaa", repo, "加 d.txt");
        Host host = new Host("d.txt");
        host.denyFix = true; // the fix turn reports a write denial (a host ends such a turn early)
        CodingState s = harness.start(task, (String) null);
        harness.drive(new HarnessRun(host, task, s, null, new Cancellation()));
        harness.drive(new HarnessRun(host, task.withWorkspaceDir(s.dir), s, "确认规格", new Cancellation()));

        assertThat(host.calls(CodingHarness.VERIFY)).hasSize(1);
        assertThat(host.workBudgets.get(CodingHarness.VERIFY)).containsExactly(CodingHarness.FIX_TOOLS);
        assertThat(host.status).isEqualTo(TaskStatus.NEEDS_CONFIRMATION);
        assertThat(s.waitingOn).isEqualTo(CodingHarness.VERIFY);
        assertThat(host.asks).last().asString().contains("权限被拒绝", "回复「继续」");

        // Once permissions are back, replying re-checks the tree instead of handing the old failure to a model again.
        harness.drive(new HarnessRun(host, task.withWorkspaceDir(s.dir), s, "继续", new Cancellation()));
        assertThat(host.status).isEqualTo(TaskStatus.DONE);
        assertThat(host.calls(CodingHarness.VERIFY)).hasSize(1);
    }

    @Test
    void aFailureInAModuleTheChangeCantAffectIsReportedInsteadOfHandedToAFixer() throws Exception {
        Path repo = repo();
        module(repo, "core");
        module(repo, "runtime", "core");
        module(repo, "orchestrator", "runtime");
        git(repo, "add", "-A");
        git(repo, "commit", "-q", "-m", "modules");
        CodingHarness harness = new CodingHarness(60);
        Task task = task("t-0307-aaaa", repo, "改 orchestrator 的 A.java");
        Host host = new Host("orchestrator/src/main/java/A.java");
        host.spec = """
                ## 目标
                改 A.java。

                ## 不做
                无

                ## 验收标准
                1. 验证命令通过

                ## 验证命令
                ```
                echo "[ERROR] Failed to execute goal maven-surefire-plugin:3.5.3:test (default-test) on project runtime: There are test failures." >&2; exit 1
                ```
                """;
        CodingState s = harness.start(task, (String) null);
        harness.drive(new HarnessRun(host, task, s, null, new Cancellation()));
        harness.drive(new HarnessRun(host, task.withWorkspaceDir(s.dir), s, "确认规格", new Cancellation()));

        // The failure is runtime's, which doesn't depend on orchestrator: the platform asks instead of fixing.
        assertThat(host.calls(CodingHarness.VERIFY)).isEmpty();
        assertThat(host.status).isEqualTo(TaskStatus.NEEDS_CONFIRMATION);
        assertThat(s.waitingOn).isEqualTo(CodingHarness.VERIFY);
        assertThat(host.asks).last().asString().contains("碰不到的模块", "runtime", "继续");

        // The person said to go on: now a fix round runs.
        harness.drive(new HarnessRun(host, task.withWorkspaceDir(s.dir), s, "继续", new Cancellation()));
        assertThat(host.calls(CodingHarness.VERIFY)).hasSize(1);
    }

    @Test
    void theSpecAndDeliveryNoteHandedInWithTheToolsAreWhatThePlatformKeeps() throws Exception {
        Path repo = repo();
        CodingHarness harness = new CodingHarness(60);
        Task task = task("t-0222-aaaa", repo, "加 w.txt");
        Host host = new Host("w.txt");
        host.submits = true;
        CodingState s = harness.start(task, (String) null);
        harness.drive(new HarnessRun(host, task, s, null, new Cancellation()));
        assertThat(s.criteria).hasSize(2); // read from what was handed in, not the one-line reply
        assertThat(s.verifyCommands).hasSize(2);

        harness.drive(new HarnessRun(host, task.withWorkspaceDir(s.dir), s, "确认规格", new Cancellation()));
        assertThat(s.handoff).startsWith("- w.txt — 新建");
        assertThat(harness.taskTools()).containsExactly("mcp__superagent__spec_submit", "mcp__superagent__delivery_submit",
                "mcp__superagent__coding_continue", "mcp__superagent__coding_skip_step", "mcp__superagent__coding_deliver",
                "mcp__superagent__coding_set_verify_commands", "mcp__superagent__coding_wait");
        // The spec turn is read-only and has no MCP tools, so its prompt must not tell the model to call spec_submit.
        assertThat(host.calls(CodingHarness.SPEC).get(0).prompt()).doesNotContain("spec_submit");
    }

    @Test
    void theSpecIsWrittenByTheCheaperPlannerModelInAConversationOfItsOwn() throws Exception {
        Path repo = repo();
        CodingHarness harness = new CodingHarness(60);
        Task task = task("t-0220-aaaa", repo, "加 u.txt");
        Host host = new Host("u.txt");
        host.planner = new HarnessHost.Model("kimi-k3", "kimi");
        CodingState s = harness.start(task, (String) null);
        harness.drive(new HarnessRun(host, task, s, null, new Cancellation()));
        harness.drive(new HarnessRun(host, task.withWorkspaceDir(s.dir), s, "确认规格", new Cancellation()));

        Call spec = host.calls(CodingHarness.SPEC).get(0);
        assertThat(spec.model()).isEqualTo("kimi-k3"); // planning is cheap work: the cheaper model writes the spec
        assertThat(spec.conversation()).isNotEqualTo(s.conversation); // in a conversation of its own
        assertThat(host.calls(CodingHarness.DEVELOP).get(0).model()).isNull(); // the work stays on the task's own model
        assertThat(s.criteria).hasSize(2); // the spec it wrote is used as before
    }

    @Test
    void aSpecTurnHasOnlyARunawayValveAndThenWritesFromWhatItRead() throws Exception {
        Path repo = repo();
        CodingHarness harness = new CodingHarness(60);
        Task task = task("t-0308-aaaa", repo, "加 u.txt");
        Host host = new Host("u.txt");
        host.planner = new HarnessHost.Model("qwen3.8-max", "qwen");
        host.specBudgetHit = true;
        CodingState s = harness.start(task, (String) null);
        harness.drive(new HarnessRun(host, task, s, null, new Cancellation()));

        // No short fixed limit: the valve only stops a runaway, and then the same conversation writes the spec.
        assertThat(host.readOnlyBudgets.get(CodingHarness.SPEC))
                .containsExactly(CodingHarness.SPEC_RUNAWAY_TOOLS, CodingHarness.CONCLUDE_TOOLS);
        List<Call> calls = host.calls(CodingHarness.SPEC);
        assertThat(calls).hasSize(2);
        assertThat(calls.get(1).conversation()).isEqualTo(calls.get(0).conversation());
        assertThat(calls.get(1).first()).isFalse();
        assertThat(calls.get(1).prompt()).contains("不要再调用工具");
        assertThat(s.spec).contains("## 目标");
        assertThat(host.status).isNotEqualTo(TaskStatus.ERROR);
    }

    @Test
    void aTaskIsCheckedByThePlatformFixedWhenItFailsAndMergedAsOneCommit() throws Exception {
        Path repo = repo();
        CodingHarness harness = new CodingHarness(60);
        Task task = task("t-0001-aaaa", repo, "加 hello.txt");
        Host host = new Host("hello.txt");
        CodingState s = harness.start(task, (String) null);
        assertThat(s.mode).isEqualTo("local");
        assertThat(s.delivery).isEqualTo("merge");

        harness.drive(new HarnessRun(host, task, s, null, new Cancellation()));
        // Stops for the user to approve the spec, having read its criteria and commands.
        assertThat(host.status).isEqualTo(TaskStatus.NEEDS_CONFIRMATION);
        assertThat(s.waitingOn).isEqualTo(CodingHarness.SPEC);
        assertThat(s.criteria).hasSize(2);
        assertThat(s.verifyCommands).containsExactly("test -f hello.txt", "grep -q hi hello.txt");
        // What the chat shows for approval: the criteria and commands, and the answer that approves them.
        assertThat(host.asks.get(0)).contains("hello.txt 存在", "`grep -q hi hello.txt`", "回复「确认规格」");
        assertThat(Path.of(s.dir)).isNotEqualTo(repo).exists();   // its own worktree, not the user's checkout
        assertThat(git(repo, "status", "--porcelain")).isEmpty();  // the user's checkout is untouched

        harness.drive(new HarnessRun(host, task.withWorkspaceDir(s.dir), s, "确认规格", new Cancellation()));

        assertThat(host.status).isEqualTo(TaskStatus.DONE);
        assertThat(host.told).anySatisfy(t -> assertThat(t).contains("验证第 1 轮没通过", "正在自动修复")); // told the chat
        // One review, which also checks the criteria, before delivery.
        assertThat(s.reviews).extracting(HarnessState.ReviewRound::kind).containsExactly("review");
        assertThat(s.steps).extracting(st -> st.key).doesNotContain(CodingHarness.ACCEPT);
        // The agent said "all passed"; the platform's check said otherwise, and the fix round put it right.
        assertThat(s.rounds).hasSize(2);
        assertThat(s.rounds.get(0).passed()).isFalse();
        assertThat(s.rounds.get(1).passed()).isTrue();
        assertThat(s.criteria).allMatch(HarnessState.Criterion::met);
        // Merged into main as one commit; the worktree and its branch are gone.
        assertThat(Files.readString(repo.resolve("hello.txt"))).isEqualTo("hi\n");
        assertThat(git(repo, "log", "--format=%s", "-1")).isEqualTo("feat(repo): 加 hello.txt");
        assertThat(git(repo, "rev-list", "--count", "HEAD")).isEqualTo("2");
        assertThat(Path.of(s.dir)).doesNotExist();
        assertThat(git(repo, "branch", "--list", s.branch)).isEmpty();
        assertThat(s.deliveryResult).isEqualTo(git(repo, "rev-parse", "HEAD"));
    }

    @Test
    void aRepositoryThatAsksForAPersonStopsBeforeDeliveringUntilThePlatformSaysMerged() throws Exception {
        Path repo = repo();
        CodingHarness harness = new CodingHarness(60);
        Task task = task("t-0401-aaaa", repo, "加 hello.txt");
        Host host = new Host("hello.txt");
        host.mergeRole = "OWNER_OR_REVIEWER";
        CodingState s = harness.start(task, new TaskParams(repo.toString(), null, null, null, null, true));
        harness.drive(new HarnessRun(host, task, s, null, new Cancellation()));
        harness.drive(new HarnessRun(host, task.withWorkspaceDir(s.dir), s, "确认规格", new Cancellation()));

        // Work done, checked and reviewed: it stops for the person instead of merging by itself.
        assertThat(host.status).isEqualTo(TaskStatus.NEEDS_CONFIRMATION);
        assertThat(s.waitKind).isEqualTo(com.superagent.core.advancement.WaitKind.MERGE_APPROVAL.name());
        assertThat(host.asks.get(host.asks.size() - 1)).contains("评审队列", "不会合并");
        assertThat(git(repo, "rev-list", "--count", "HEAD")).isEqualTo("1");
        assertThat(repo.resolve("hello.txt")).doesNotExist();

        // "继续" is not that person's yes: it stops on the same gate again, and nothing lands.
        harness.drive(new HarnessRun(host, task.withWorkspaceDir(s.dir), s, "继续", new Cancellation()));
        assertThat(host.status).isEqualTo(TaskStatus.NEEDS_CONFIRMATION);
        assertThat(git(repo, "rev-list", "--count", "HEAD")).isEqualTo("1");

        // The platform records a reviewer's yes: the delivery goes through.
        Task merged = task.withMergeState(MergeState.MERGED, Instant.now(), "owner", Instant.now(), "看过了")
                .withWorkspaceDir(s.dir);
        harness.drive(new HarnessRun(host, merged, s, "继续", new Cancellation()));
        assertThat(host.status).isEqualTo(TaskStatus.DONE);
        assertThat(Files.readString(repo.resolve("hello.txt"))).isEqualTo("hi\n");
    }

    @Test
    void aRejectedDeliveryGoesToTheDeveloperAndThenWaitsForThePersonAgain() throws Exception {
        Path repo = repo();
        CodingHarness harness = new CodingHarness(60);
        Task task = task("t-0402-aaaa", repo, "加 hello.txt");
        Host host = new Host("hello.txt");
        CodingState s = harness.start(task, new TaskParams(repo.toString(), null, null, null, null, true));
        harness.drive(new HarnessRun(host, task, s, null, new Cancellation()));
        harness.drive(new HarnessRun(host, task.withWorkspaceDir(s.dir), s, "确认规格", new Cancellation()));
        assertThat(host.status).isEqualTo(TaskStatus.NEEDS_CONFIRMATION);

        Task rejected = task.withMergeState(MergeState.REJECTED, Instant.now(), "owner", Instant.now(), "缺测试")
                .withWorkspaceDir(s.dir);
        harness.drive(new HarnessRun(host, rejected, s, "缺测试", new Cancellation()));

        // The developer had another round; the work is checked and reviewed again.
        assertThat(host.calls(CodingHarness.DEVELOP)).hasSize(2);
        assertThat(s.rounds.get(s.rounds.size() - 1).passed()).isTrue();
        // A rejection is not an approval: it waits for the person once more, still delivering nothing.
        assertThat(host.status).isEqualTo(TaskStatus.NEEDS_CONFIRMATION);
        assertThat(s.waitKind).isEqualTo(com.superagent.core.advancement.WaitKind.MERGE_APPROVAL.name());
        assertThat(git(repo, "rev-list", "--count", "HEAD")).isEqualTo("1");
    }

    @Test
    void failedVerificationAfterRebaseIsFixedAndMergedAutomatically() throws Exception {
        Path repo = repo();
        CodingHarness harness = new CodingHarness(60);
        Task task = task("t-rebase-fix", repo, "加 rebase.txt");
        Host host = new Host("rebase.txt");
        host.spec = """
                ## 目标
                新建 rebase.txt。
                ## 验收标准
                1. 文件存在。
                ## 验证命令
                test -f rebase.txt
                test ! -f trigger || grep -q hi rebase.txt
                ## 实现思路
                新建文件。
                """;
        CodingState state = harness.start(task, (String) null);
        harness.drive(new HarnessRun(host, task, state, null, new Cancellation()));
        Files.writeString(repo.resolve("trigger"), "base changed\n");
        git(repo, "add", "trigger");
        git(repo, "commit", "-m", "base changes checks");

        harness.drive(new HarnessRun(host, task.withWorkspaceDir(state.dir), state, "确认", new Cancellation()));

        assertThat(host.status).isEqualTo(TaskStatus.DONE);
        assertThat(Files.readString(repo.resolve("rebase.txt"))).isEqualTo("hi\n");
        assertThat(host.calls(CodingHarness.VERIFY)).hasSize(1);
        assertThat(state.rounds).anyMatch(r -> !r.passed()).anyMatch(CodingState.Round::passed);
    }

    @Test
    void twoTasksOnOneBranchEachWorkApartAndTheSecondRebasesBeforeItMerges() throws Exception {
        Path repo = repo();
        CodingHarness harness = new CodingHarness(60);
        Task a = task("t-0002-aaaa", repo, "加 a.txt");
        Task b = task("t-0003-bbbb", repo, "加 b.txt");
        Host ha = new Host("a.txt");
        Host hb = new Host("b.txt");
        CodingState sa = harness.start(a, (String) null);
        CodingState sb = harness.start(b, (String) null);
        harness.drive(new HarnessRun(ha, a, sa, null, new Cancellation()));
        harness.drive(new HarnessRun(hb, b, sb, null, new Cancellation()));
        assertThat(sa.dir).isNotEqualTo(sb.dir);
        assertThat(sa.baseSha).isEqualTo(sb.baseSha);

        harness.drive(new HarnessRun(ha, a.withWorkspaceDir(sa.dir), sa, "确认", new Cancellation()));
        harness.drive(new HarnessRun(hb, b.withWorkspaceDir(sb.dir), sb, "确认", new Cancellation()));

        assertThat(ha.status).isEqualTo(TaskStatus.DONE);
        assertThat(hb.status).isEqualTo(TaskStatus.DONE);
        assertThat(sb.deliveryNote).contains("变基");                    // B started before A merged
        assertThat(git(repo, "log", "--format=%s")).isEqualTo("feat(repo): 加 b.txt\nfeat(repo): 加 a.txt\ninit");
        assertThat(repo.resolve("a.txt")).exists();
        assertThat(repo.resolve("b.txt")).exists();
    }

    /** A restart while delivering, where git cannot be run (e.g. no sandbox driver): said to the user, not thrown. */
    @Test
    void aRestartCheckThatCannotRunGitTellsTheUserInsteadOfCrashing() throws Exception {
        CodingHarness harness = new CodingHarness(60);
        Path notARepo = Files.createDirectories(tmp.resolve("not-a-repo"));
        Task task = task("t-0991-aaaa", notARepo, "加 z.txt");
        Host host = new Host("z.txt");
        CodingState s = harness.start(task, (String) null);
        s.steps.forEach(st -> st.status = HarnessState.Status.DONE);
        HarnessState.Step deliver = new HarnessState.Step(CodingHarness.DELIVER, "交付");
        deliver.status = HarnessState.Status.RUNNING;
        s.steps.add(deliver);
        s.mode = "local";
        s.repoRoot = notARepo.toRealPath().toString();
        s.branch = "agent/t-0991-aaaa";
        s.delivery = "merge";

        harness.afterRestart(task, s, host);

        assertThat(host.told).anySatisfy(t -> assertThat(t).contains("重启后检查合并现场失败"));
    }

    /** Where no machine holds a local repository (the shared Workers): refused up front, and a task begun on one ends. */
    @Test
    void aLocalRepositoryNeedsAMachineHoldingItAndATaskBegunOnOneEndsWithoutIt() throws Exception {
        Path repo = repo();
        CodingHarness harness = new CodingHarness(60);
        Host host = new Host("y.txt");
        host.noLocalMachine = true;
        assertThatThrownBy(() -> harness.precheck(new TaskParams(repo.toString(), null, null, null), "tester", host))
                .hasMessageContaining("我的电脑");

        host.noLocalMachine = false;
        Task task = task("t-0090-cccc", repo, "加 y.txt");
        CodingState s = harness.start(task, (String) null);
        harness.drive(new HarnessRun(host, task, s, null, new Cancellation()));
        assertThat(host.status).as("waits on its spec").isEqualTo(TaskStatus.NEEDS_CONFIRMATION);

        host.noLocalMachine = true; // and then the Workers came
        harness.drive(new HarnessRun(host, task, s, "确认", new Cancellation()));
        assertThat(host.status).isEqualTo(TaskStatus.ERROR);
        assertThat(host.error).contains("本机仓库现在用不了", "本机仓库要等「我的电脑」上线后才能用"); // why, as the machine said
    }

    @Test
    void aLocalRepositoryOutsideTheAllowedDirectoriesIsRefusedAndTokensGoOnlyToTheirOwnSite() throws Exception {
        Path repo = repo();
        CodingHarness harness = new CodingHarness(60);
        Task task = task("t-0004-aaaa", repo, "加 x.txt");
        Host host = new Host("x.txt");
        // Checked before the task is even created: the chat hears it, not a task that stops later.
        harness.precheck(new TaskParams(repo.toString(), null, null, null), "tester", host);
        assertThatThrownBy(() -> harness.precheck(new TaskParams(repo.toString(), "nope", null, null), "tester", host)).hasMessageContaining("没有分支 nope");
        assertThatThrownBy(() -> harness.precheck(new TaskParams(repo.toString(), null, "pr", null), "tester", host)).hasMessageContaining("合并回本地分支");
        assertThatThrownBy(() -> harness.precheck(new TaskParams("http://git.example.com/a/b.git", null, null, null), "tester", host))
                .hasMessageContaining("按 http 地址授权的 GitLab");
        // Never the server's own ssh keys, never a host the user hasn't authorized.
        assertThatThrownBy(() -> harness.precheck(new TaskParams("git@github.com:o/r.git", null, null, null), "tester", host)).hasMessageContaining("只支持 https");
        assertThatThrownBy(() -> harness.precheck(new TaskParams("https://10.0.0.5/team/app.git", null, null, null), "tester", host))
                .hasMessageContaining("不在其中");
        host.roots = List.of(Files.createDirectories(tmp.resolve("allowed")));
        assertThatThrownBy(() -> harness.precheck(new TaskParams(repo.toString(), null, null, null), "tester", host)).hasMessageContaining("不在允许的代码目录里");
        CodingState s = harness.start(task, (String) null);
        harness.drive(new HarnessRun(host, task, s, null, new Cancellation()));
        assertThat(host.status).isEqualTo(TaskStatus.NEEDS_CONFIRMATION);
        assertThat(host.asks.get(0)).contains("不在允许的代码目录里");
        assertThat(s.dir).isNull();

        // A GitLab token goes only to the site it was verified on, over the same scheme: one authorized over https is
        // never reached over http; one on the company network without a certificate (authorized over http) is.
        // GitHub's only to github.com, over https.
        String site = "https://gitlab.example.com";
        assertThat(PullRequests.connectorFor("https://gitlab.example.com/team/app.git", site)).isEqualTo(PullRequests.GITLAB);
        assertThat(PullRequests.connectorFor("https://evil.example.net/team/app.git", site)).isNull();
        assertThat(PullRequests.connectorFor("http://gitlab.example.com/team/app.git", site)).isNull();
        String internal = "http://git.corp:8080";
        assertThat(PullRequests.connectorFor("http://git.corp:8080/team/app.git", internal)).isEqualTo(PullRequests.GITLAB);
        assertThat(PullRequests.connectorFor("https://git.corp:8080/team/app.git", internal)).isNull();
        assertThat(PullRequests.connectorFor("http://git.corp/team/app.git", internal)).isNull(); // another port
        assertThat(PullRequests.siteOf("http://git.corp:8080/team/app.git")).isEqualTo(internal);
        assertThat(PullRequests.connectorFor("https://github.com/o/r.git", null)).isEqualTo(PullRequests.GITHUB);
        assertThat(PullRequests.connectorFor("http://github.com/o/r.git", null)).isNull();

        // A remote is checked on its host's API (the control plane runs no git): what each answer tells the owner.
        String app = "https://gitlab.example.com/team/app.git";
        assertThat(PullRequests.problem(app, "main", 200, 200)).isNull();
        assertThat(PullRequests.problem(app, null, 200, null)).isNull();
        assertThat(PullRequests.problem(app, "dev", 200, 404)).contains("没有分支 dev");
        assertThat(PullRequests.problem(app, null, 404, null)).contains("读不到仓库");
        assertThat(PullRequests.problem(app, null, 401, null)).contains("更换");
        assertThat(PullRequests.problem(app, null, -1, null)).contains("连不上 https://gitlab.example.com");
    }


    // --- the review loop ---

    /** A task through its spec, approved: the loop then runs to delivery or a stop. */
    private CodingState approved(CodingHarness harness, Task task, Host host) {
        CodingState s = harness.start(task, (String) null);
        harness.drive(new HarnessRun(host, task, s, null, new Cancellation()));
        harness.drive(new HarnessRun(host, task.withWorkspaceDir(s.dir), s, "确认规格", new Cancellation()));
        return s;
    }

    @Test
    void anIssueGoesBackToTheDeveloperInItsOwnConversationAndIsVerifiedAndReviewedAgain() throws Exception {
        Path repo = repo();
        Task task = task("t-0101-aaaa", repo, "加 r.txt");
        Host host = new Host("r.txt");
        host.reviewerModel = "gpt-5";
        host.scribble = true;
        host.reviews.add("## 问题\n- [严重] 没有处理空输入 | r.txt:1\n- [建议] 可以加注释 | r.txt:1\n## 结论\nVERDICT: FAIL");
        CodingState s = approved(new CodingHarness(60), task, host);

        assertThat(host.status).isEqualTo(TaskStatus.DONE);
        assertThat(s.reviews).extracting(HarnessState.ReviewRound::round, HarnessState.ReviewRound::kind,
                        HarnessState.ReviewRound::passed, HarnessState.ReviewRound::blocking)
                .containsExactly(org.assertj.core.groups.Tuple.tuple(1, "review", false, 1),
                        org.assertj.core.groups.Tuple.tuple(2, "review", true, 0));
        // The reviewer: another model, a new conversation every time, never the developer's.
        List<Call> looks = host.calls(CodingHarness.REVIEW);
        assertThat(looks).hasSize(2).allMatch(c -> "gpt-5".equals(c.model()) && c.first() && !c.conversation().equals(s.conversation));
        assertThat(looks.stream().map(Call::conversation).distinct()).hasSize(2);
        assertThat(host.recorded).singleElement().extracting(TaskModelChoice::model).isEqualTo("gpt-5");
        // The fix: the developer's own conversation, carrying on, with only the must-fix issue (a stray suggestion is dropped).
        Call fix = host.calls(CodingHarness.DEVELOP).get(1);
        assertThat(fix.conversation()).isEqualTo(s.conversation);
        assertThat(fix.first()).isFalse();
        assertThat(fix.prompt()).contains("没有处理空输入").doesNotContain("可以加注释");
        // Verified again after the fix; the second review was told what went back.
        assertThat(s.rounds).hasSize(3);
        assertThat(looks.get(1).prompt()).contains("#1 没有处理空输入");
        // The reviewer finds the change itself in the workspace: no diff is pasted into the prompt.
        assertThat(looks.get(0).prompt()).doesNotContain("这是复审")
                .contains("git diff --stat " + CodingPrompts.shortSha(s.baseSha) + "..HEAD", "r.txt"); // its file list
        assertThat(looks.get(1).prompt()).contains("这是复审", "上一轮审查之后的改动", "git diff --stat")
                .doesNotContain("git diff --stat " + CodingPrompts.shortSha(s.baseSha) + "..HEAD"); // from the last look, not the base
        assertThat(looks).allMatch(c -> !c.prompt().contains("+++ b/"));
        assertThat(s.reviewedSha).isNull(); // passed: the next look, if any, is a whole one
        // The reviewer only reads: what it wrote is gone, and the round says so.
        assertThat(s.reviews.get(0).reverted()).isTrue();
        assertThat(repo.resolve("notes.md")).doesNotExist();
        assertThat(Files.readString(repo.resolve("r.txt"))).isEqualTo("hi\n");
        assertThat(host.output).contains("第 1 轮审查（gpt-5）：1 个问题交回修复");
    }

    @Test
    void theReviewChecksEachCriterionAndAMissingVerdictIsAskedAgain() throws Exception {
        Path repo = repo();
        Task task = task("t-0102-aaaa", repo, "加 a.txt");
        Host host = new Host("a.txt");
        host.reviews.add("## 验收标准\n1. ✅\n2. ❌ | 内容不是 hi\n## 问题\n无\n## 结论\nVERDICT: PASS"); // a ❌ fails, whatever the verdict
        host.reviews.add("## 验收标准\n1. ✅\n2. ✅\n## 问题\n无");                                   // no VERDICT line: asked again
        CodingState s = approved(new CodingHarness(60), task, host);

        assertThat(host.status).isEqualTo(TaskStatus.DONE);
        // The answer without a verdict made no round of its own: the one asked again (a pass) did.
        assertThat(s.reviews).extracting(HarnessState.ReviewRound::verdict, HarnessState.ReviewRound::passed)
                .containsExactly(org.assertj.core.groups.Tuple.tuple("PASS", false), org.assertj.core.groups.Tuple.tuple("PASS", true));
        assertThat(host.calls(CodingHarness.REVIEW)).hasSize(3);
        assertThat(host.developTurns).isEqualTo(2); // one fix for the ❌, none invented for the missing verdict
        assertThat(s.reviews.get(0).findings()).singleElement().satisfies(f -> {
            assertThat(f.id()).isEqualTo("AC2");
            assertThat(f.text()).contains("内容是 hi");
        });
        assertThat(host.calls(CodingHarness.DEVELOP).get(1).prompt()).contains("验收 2", "内容不是 hi");
        assertThat(host.calls(CodingHarness.REVIEW).get(0).prompt()).contains("1. a.txt 存在", "只找必须修的问题", "最多 5 条");
        assertThat(s.criteria).allMatch(HarnessState.Criterion::met);
    }

    @Test
    void aSuggestionIsDroppedAndNeverSendsTheWorkBack() throws Exception {
        Path repo = repo();
        Host host = new Host("s.txt");
        host.reviews.add("## 问题\n- [建议] 变量名可以更清楚 | s.txt:1\n## 结论\nVERDICT: PASS");
        CodingState s = approved(new CodingHarness(60), task("t-0103-aaaa", repo, "加 s.txt"), host);

        assertThat(host.status).isEqualTo(TaskStatus.DONE);
        assertThat(host.developTurns).isEqualTo(1);
        assertThat(s.reviews.get(0).passed()).isTrue();
        assertThat(s.reviews.get(0).findings()).isEmpty();
        // No other model to pick: the developer's own, but still in a conversation of its own.
        assertThat(host.calls(CodingHarness.REVIEW)).singleElement()
                .satisfies(c -> assertThat(c.conversation()).isNotEqualTo(s.conversation));
    }

    @Test
    void theDeveloperMayObjectAndTheReviewerRules() throws Exception {
        Path repo = repo();
        Host host = new Host("o.txt");
        host.reviews.add("## 问题\n- [一般] 应该处理空文件 | o.txt:1\nVERDICT: FAIL");
        host.fixReplies.add("问题 #1：不同意 | 规格没要求处理空文件");
        host.reviews.add("## 裁定\n裁定 #1：驳回 | 空文件会让 grep 失败\n## 问题\n- [一般] #1 应该处理空文件 | o.txt:1\nVERDICT: FAIL");
        host.fixReplies.add("问题 #1：不同意 | 验证命令里已经保证文件非空");
        host.reviews.add("裁定 #1：接受 | 说得对\n- [一般] #1 应该处理空文件 | o.txt:1\nVERDICT: FAIL");
        CodingState s = approved(new CodingHarness(60), task("t-0104-aaaa", repo, "加 o.txt"), host);

        assertThat(host.status).isEqualTo(TaskStatus.DONE);
        assertThat(host.calls(CodingHarness.REVIEW).get(1).prompt()).contains("开发不同意", "规格没要求处理空文件");
        List<HarnessState.ReviewRound> reviews = s.reviews.stream().filter(r -> r.kind().equals("review")).toList();
        assertThat(reviews.get(1).rebuttals()).singleElement().extracting(HarnessState.Rebuttal::ruling).isEqualTo("rejected");
        assertThat(reviews.get(1).passed()).isFalse();
        assertThat(reviews.get(2).rebuttals()).singleElement().extracting(HarnessState.Rebuttal::ruling).isEqualTo("accepted");
        assertThat(reviews.get(2).findings()).singleElement().extracting(HarnessState.Finding::state).isEqualTo("waived");
        assertThat(reviews.get(2).passed()).isTrue();
    }

    @Test
    void anIssueThatOutlivesTwoFixesStopsTheLoopAndTheUserMayDeliver() throws Exception {
        Path repo = repo();
        Host host = new Host("p.txt");
        for (int i = 0; i < 3; i++) {
            host.reviews.add("- [严重] 读取文件时没有关闭流 | p.txt:" + (i + 1) + "\nVERDICT: FAIL"); // no id kept: matched by place and words
        }
        CodingHarness harness = new CodingHarness(60);
        Task task = task("t-0105-aaaa", repo, "加 p.txt");
        CodingState s = approved(harness, task, host);

        assertThat(host.status).isEqualTo(TaskStatus.NEEDS_CONFIRMATION);
        assertThat(s.waitingOn).isEqualTo(CodingHarness.REVIEW);
        assertThat(s.stopReason).contains("修了 2 轮还在");
        assertThat(host.asks.get(host.asks.size() - 1)).contains("#1 读取文件时没有关闭流", "每轮的变化", "第 3 轮审查", "确认交付");
        assertThat(host.developTurns).isEqualTo(3); // two fixes, not a third

        harness.drive(new HarnessRun(host, task.withWorkspaceDir(s.dir), s, "确认交付", new Cancellation()));
        assertThat(host.status).isEqualTo(TaskStatus.DONE);
        assertThat(s.stopReason).isNull();
    }

    @Test
    void theRoundAndSpendLimitsStopTheLoopAndFeedbackStartsItAgain() throws Exception {
        Path repo = repo();
        Host host = new Host("q.txt");
        host.limits = new ReviewLoop.Limits(2, 30);
        host.reviews.add("- [严重] 甲问题 | q.txt:1\nVERDICT: FAIL");
        host.reviews.add("- [一般] 完全不同的乙问题 | other.txt:9\nVERDICT: FAIL");
        CodingHarness harness = new CodingHarness(60);
        Task task = task("t-0106-aaaa", repo, "加 q.txt");
        CodingState s = approved(harness, task, host);

        assertThat(host.status).isEqualTo(TaskStatus.NEEDS_CONFIRMATION);
        assertThat(s.stopReason).contains("上限（2 轮）");

        // The user's words go to the developer; the rules count afresh, and the next round passes.
        harness.drive(new HarnessRun(host, task.withWorkspaceDir(s.dir), s, "乙问题按这个思路改：先判空", new Cancellation()));
        assertThat(host.calls(CodingHarness.DEVELOP).get(host.calls(CodingHarness.DEVELOP).size() - 1).prompt())
                .contains("先判空", "完全不同的乙问题");
        assertThat(host.status).isEqualTo(TaskStatus.DONE);

        // Spend: the first failing round already stops once the task has spent the limit.
        Path repo2 = Files.createDirectories(tmp.resolve("other"));
        Host dear = new Host("d.txt");
        dear.roots = List.of(tmp);
        dear.spent = new BigDecimal("101"); // past the default spend limit
        dear.reviews.add("- [严重] 甲问题 | d.txt:1\nVERDICT: FAIL");
        CodingState d = approved(harness, task("t-0107-aaaa", repo(repo2), "加 d.txt"), dear);
        assertThat(dear.status).isEqualTo(TaskStatus.NEEDS_CONFIRMATION);
        assertThat(d.stopReason).contains("费用上限");
    }

    @Test
    void theReviewLimitsDefaultToTwelveRoundsAndOneHundredDollarsWhenNothingIsStored() {
        Host host = new Host("d.txt");
        host.defaultSettings = true;
        ReviewLoop.Limits limits = CodingHarness.reviewLimits(host);
        assertThat(limits.maxRounds()).isEqualTo(12);
        assertThat(limits.maxSpend()).isEqualTo(100.0);

        // The settings page shows the same defaults, so a company that never set them sees what the loop uses.
        List<SettingSpec> specs = new CodingHarness(60).settings();
        assertThat(specs).filteredOn(s -> s.key().equals(CodingHarness.REVIEW_MAX_ROUNDS))
                .singleElement().extracting(SettingSpec::defaultValue).isEqualTo("12");
        assertThat(specs).filteredOn(s -> s.key().equals(CodingHarness.REVIEW_MAX_SPEND))
                .singleElement().extracting(SettingSpec::defaultValue).isEqualTo("100.0");
    }

    @Test
    void aTaskStartedWithASeparateAcceptanceStepSkipsItAndDelivers() throws Exception {
        Path repo = repo();
        Host host = new Host("l.txt");
        CodingHarness harness = new CodingHarness(60);
        Task task = task("t-0108-aaaa", repo, "加 l.txt");
        CodingState s = harness.start(task, (String) null);
        s.steps.add(s.steps.size() - 1, new HarnessState.Step(CodingHarness.ACCEPT, "验收")); // as tasks were made before
        harness.drive(new HarnessRun(host, task, s, null, new Cancellation()));
        harness.drive(new HarnessRun(host, task.withWorkspaceDir(s.dir), s, "确认规格", new Cancellation()));

        assertThat(host.status).isEqualTo(TaskStatus.DONE);
        assertThat(host.calls(CodingHarness.ACCEPT)).isEmpty();
        assertThat(s.reviews).extracting(HarnessState.ReviewRound::kind).containsExactly("review");
    }


    // --- conflicts at delivery ---

    /** Both sides kept: main's line and the task's. */
    private static String keepBoth(Path dir) {
        write(dir.resolve("shared.txt"), "main\nhi\n");
        // What a skill install does every turn: the tracked file under the platform's folder is deleted.
        try {
            Files.deleteIfExists(dir.resolve(".superagent/skills/a/SKILL.md"));
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        return "shared.txt：保留了 main 的一行和本任务的 hi";
    }

    private static void write(Path p, String text) {
        try {
            Files.writeString(p, text);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    /** A repository with shared.txt, a task that changes it, its spec approved after main changed the same line. */
    private CodingState conflicted(CodingHarness harness, Task task, Host host, Path repo) throws Exception {
        CodingState s = harness.start(task, (String) null);
        harness.drive(new HarnessRun(host, task, s, null, new Cancellation()));
        Files.writeString(repo.resolve("shared.txt"), "main\n");
        git(repo, "commit", "-q", "-am", "main 改了 shared");
        harness.drive(new HarnessRun(host, task.withWorkspaceDir(s.dir), s, "确认规格", new Cancellation()));
        return s;
    }

    /** The repository tracks a file under the platform's .superagent/ folder (as this project's does). */
    private Path sharedRepo() throws Exception {
        return sharedRepo(true);
    }

    private Path sharedRepo(boolean trackedSkill) throws Exception {
        Path repo = repo();
        if (trackedSkill) {
            Files.createDirectories(repo.resolve(".superagent/skills/a"));
            Files.writeString(repo.resolve(".superagent/skills/a/SKILL.md"), "tracked skill\n");
        }
        Files.writeString(repo.resolve("shared.txt"), "base\n");
        git(repo, "add", "-A");
        git(repo, "commit", "-q", "-m", "add shared");
        return repo;
    }

    private static boolean rebasing(Path dir) throws Exception {
        return Files.isDirectory(Path.of(git(dir, "rev-parse", "--absolute-git-dir")).resolve("rebase-merge"));
    }

    @Test
    void aConflictOnTheSameLineIsResolvedKeepingBothSidesAndMergedAsOneCommit() throws Exception {
        Path repo = sharedRepo();
        CodingHarness harness = new CodingHarness(60);
        Task task = task("t-0201-aaaa", repo, "改 shared.txt");
        Host host = new Host("shared.txt");
        host.reviewerModel = "gpt-5";
        CodingState s = conflicted(harness, task, host, repo);

        assertThat(host.status).isEqualTo(TaskStatus.DONE);
        assertThat(Files.readString(repo.resolve("shared.txt"))).isEqualTo("main\nhi\n");
        assertThat(git(repo, "log", "--format=%s", "-3")).isEqualTo("feat(repo): 改 shared.txt\nmain 改了 shared\nadd shared");
        assertThat(s.step(CodingHarness.RESOLVE).status).isEqualTo(HarnessState.Status.DONE);
        assertThat(s.steps).extracting(st -> st.key).endsWith(CodingHarness.RESOLVE, CodingHarness.DELIVER);
        // The task's two commits (the work, then its fix) were squashed first: one conflict, resolved in one go.
        assertThat(s.conflicts).singleElement().satisfies(r -> {
            assertThat(r.passed()).isTrue();
            assertThat(r.files()).containsExactly("shared.txt");
            assertThat(r.checks()).extracting(HarnessState.PlatformCheck::name).containsExactly("冲突标记", "继续变基", "验证命令", "审查");
            assertThat(r.checks()).allMatch(HarnessState.PlatformCheck::passed);
        });
        // Conflict resolution has its own compact conversation; another model reviews the result.
        Call resolve = host.calls(CodingHarness.RESOLVE).get(0);
        assertThat(resolve.conversation()).isNotEqualTo(s.conversation);
        assertThat(resolve.first()).isTrue();
        assertThat(resolve.prompt()).contains("shared.txt", "<<<<<<<", "main 改了 shared", "规格");
        assertThat(host.calls(CodingHarness.RESOLVE_REVIEW)).singleElement()
                .satisfies(c -> assertThat(c.model()).isEqualTo("gpt-5"));
        assertThat(host.output).isNotNull();
        assertThat(s.deliveryNote).contains("自动解决了冲突");
        assertThat(git(repo, "status", "--porcelain")).isEmpty();
        // The platform's folder that a skill install wiped came back with the merge, not as part of the task's change.
        assertThat(Files.readString(repo.resolve(".superagent/skills/a/SKILL.md"))).isEqualTo("tracked skill\n");
    }

    @Test
    void aConflictIsFirstResolvedOnTheCheaperFixerModelWithAToolBudget() throws Exception {
        Path repo = sharedRepo();
        CodingHarness harness = new CodingHarness(60);
        Task task = task("t-0306-aaaa", repo, "改 shared.txt");
        Host host = new Host("shared.txt");
        host.fixer = new HarnessHost.Model("kimi-k3", "kimi");
        CodingState s = conflicted(harness, task, host, repo);

        assertThat(host.status).isEqualTo(TaskStatus.DONE);
        List<Call> resolves = host.calls(CodingHarness.RESOLVE);
        assertThat(resolves).hasSize(1);
        assertThat(resolves.get(0).model()).isEqualTo("kimi-k3");
        assertThat(host.workBudgets.get(CodingHarness.RESOLVE)).containsExactly(CodingHarness.RESOLVE_TOOLS);
        assertThat(s.conflicts).singleElement().satisfies(r -> assertThat(r.model()).isEqualTo("kimi-k3"));
    }

    @Test
    void filesTheTaskChangedStayListedWhenTheNewBaseBringsTheSameChange() throws Exception {
        Path repo = sharedRepo();
        Files.writeString(repo.resolve("other.txt"), "base\n");
        git(repo, "add", "-A");
        git(repo, "commit", "-q", "-m", "add other");
        CodingHarness harness = new CodingHarness(60);
        Task task = task("t-0204-aaaa", repo, "改 shared.txt 和 other.txt");
        Host host = new Host("shared.txt");
        host.developFiles.put("other.txt", "task\n"); // main gets this same change while the task runs
        CodingState s = harness.start(task, (String) null);
        harness.drive(new HarnessRun(host, task, s, null, new Cancellation()));
        Files.writeString(repo.resolve("shared.txt"), "main\n");
        Files.writeString(repo.resolve("other.txt"), "task\n");
        git(repo, "commit", "-q", "-am", "main 改了 shared 和 other");
        harness.drive(new HarnessRun(host, task.withWorkspaceDir(s.dir), s, "确认规格", new Cancellation()));

        assertThat(host.status).isEqualTo(TaskStatus.DONE);
        assertThat(s.baseSha).isEqualTo(git(repo, "rev-parse", "main^")); // the base moved to what main had before the merge
        // other.txt matches the new base now, so the diff against the base no longer shows it; the task did change it.
        assertThat(s.files).extracting(CodingState.ChangedFile::path).containsExactlyInAnyOrder("shared.txt", "other.txt");
        assertThat(CodingViews.view(s).get("files").toString()).contains("shared.txt", "other.txt");
        assertThat(s.patches).containsKeys("shared.txt", "other.txt");
        assertThat(CodingViews.diff(s, "other.txt")).contains("+task");
    }

    @Test
    void aConflictReviewThatNeverConcludesAsksThePersonInsteadOfCallingTheResolutionWrong() throws Exception {
        Path repo = sharedRepo();
        CodingHarness harness = new CodingHarness(60);
        Task task = task("t-0202-aaaa", repo, "改 shared.txt");
        Host host = new Host("shared.txt");
        host.resolveReviews.add(""); // the first look: no verdict
        host.resolveReviews.add(""); // asked again: still none
        CodingState s = conflicted(harness, task, host, repo);

        // Nobody judged it — so it is not "the resolution is wrong" and nothing goes back to be re-resolved.
        assertThat(host.status).isEqualTo(TaskStatus.NEEDS_CONFIRMATION);
        assertThat(host.asks).last().asString().contains("两次都没有给出结论");
        assertThat(host.calls(CodingHarness.RESOLVE)).hasSize(1);
        assertThat(s.conflicts).isEmpty();
    }

    @Test
    void aResolutionThatLeavesMarkersGoesBackAndTwoFailedRoundsStopWithTheBranchAsItWas() throws Exception {
        Path repo = sharedRepo();
        CodingHarness harness = new CodingHarness(60);
        Host host = new Host("shared.txt");
        host.resolves.add(dir -> {
            write(dir.resolve("shared.txt"), "<<<<<<< HEAD\nmain\n=======\nhi\n>>>>>>> task\n");
            return "解决了";
        });
        CodingState s = conflicted(harness, task("t-0202-aaaa", repo, "改 shared.txt"), host, repo);

        assertThat(host.status).isEqualTo(TaskStatus.DONE);
        assertThat(s.conflicts).extracting(CodingState.ConflictRound::passed).containsExactly(false, true);
        assertThat(s.conflicts.get(0).reason()).contains("冲突标记");
        assertThat(host.calls(CodingHarness.RESOLVE).get(1).prompt()).contains("还有冲突标记");
        assertThat(Files.readString(repo.resolve("shared.txt"))).isEqualTo("main\nhi\n");

        // Checks that keep failing: two goes, then the user decides; main is as it was, no rebase left half-done.
        Path repo2 = sharedRepo(Files.createDirectories(tmp.resolve("p2")));
        Host stuck = new Host("shared.txt");
        stuck.roots = List.of(tmp);
        for (int i = 0; i < 2; i++) {
            stuck.resolves.add(dir -> {
                write(dir.resolve("shared.txt"), "main\n"); // the task's side dropped: the checks fail
                return "用 main 的";
            });
        }
        Task t2 = task("t-0203-aaaa", repo2, "改 shared.txt");
        CodingState s2 = conflicted(harness, t2, stuck, repo2);
        String mainTip = git(repo2, "rev-parse", "main");
        assertThat(stuck.status).isEqualTo(TaskStatus.NEEDS_CONFIRMATION);
        assertThat(s2.waitingOn).isEqualTo(CodingHarness.RESOLVE);
        // The resolution failed the checks, and so did the fix after it.
        assertThat(s2.conflicts).extracting(CodingState.ConflictRound::passed).containsExactly(false, false);
        assertThat(s2.conflicts.get(0).reason()).contains("验证命令没有通过");
        assertThat(stuck.calls(CodingHarness.RESOLVE).get(1).prompt()).contains("变基已经完成", "验证命令没有通过");
        assertThat(stuck.asks.get(stuck.asks.size() - 1)).contains("试了 2 轮", "shared.txt", "回复「继续」");
        assertThat(rebasing(Path.of(s2.dir))).isFalse();
        // The rebase went through and was fixed on before the rounds ran out: all of it is undone.
        assertThat(git(Path.of(s2.dir), "rev-parse", "HEAD")).isEqualTo(git(repo2, "rev-parse", s2.branch));
        assertThat(git(Path.of(s2.dir), "log", "--format=%s")).doesNotContain("main 改了 shared", "解决冲突后修正");
        assertThat(s2.baseSha).isNotEqualTo(mainTip);
        assertThat(git(Path.of(s2.dir), "status", "--porcelain")).isEmpty();
        assertThat(Files.readString(repo2.resolve("shared.txt"))).isEqualTo("main\n");
        assertThat(git(repo2, "log", "--format=%s", "-1")).isEqualTo("main 改了 shared");
        assertThat(git(repo2, "rev-parse", "main")).isEqualTo(mainTip);

        // A short reply with an instruction in it is not a bare "go on": the instruction reaches the resolver.
        assertThat(CodingPrompts.bareApproval("好的，继续")).isTrue();
        assertThat(CodingPrompts.bareApproval("继续，以main为准")).isFalse();
        int before = stuck.calls(CodingHarness.RESOLVE).size();
        harness.drive(new HarnessRun(stuck, t2.withWorkspaceDir(s2.dir), s2, "继续，以main为准", new Cancellation()));
        assertThat(stuck.calls(CodingHarness.RESOLVE).get(before).prompt()).contains("继续，以main为准");
        assertThat(stuck.status).isEqualTo(TaskStatus.DONE);
        assertThat(Files.readString(repo2.resolve("shared.txt"))).isEqualTo("main\nhi\n");
    }

    @Test
    void contradictoryIntentsStopForTheUserAndTheirWordAtDeliveryGoesToTheResolver() throws Exception {
        Path repo = sharedRepo();
        CodingHarness harness = new CodingHarness(60);
        Task task = task("t-0204-aaaa", repo, "改 shared.txt");
        Host host = new Host("shared.txt");
        host.resolves.add(dir -> "看了两边。\nCONFLICT: INTENT\nmain 把这一行改成了 main，本任务改成了 hi，含义互斥。推荐保留双方各一行。");
        CodingState s = conflicted(harness, task, host, repo);

        assertThat(host.status).isEqualTo(TaskStatus.NEEDS_CONFIRMATION);
        assertThat(s.waitingOn).isEqualTo(CodingHarness.RESOLVE);
        assertThat(host.asks.get(host.asks.size() - 1)).contains("意图互相矛盾", "推荐保留双方各一行").doesNotContain("CONFLICT: INTENT");
        assertThat(rebasing(Path.of(s.dir))).isFalse();

        // Stopped at delivery as a task from before this step would be: the user's words reach the resolver.
        s.steps.removeIf(st -> st.key.equals(CodingHarness.RESOLVE));
        s.step(CodingHarness.DELIVER).status = HarnessState.Status.WAITING;
        s.waitingOn = CodingHarness.DELIVER;
        int before = host.calls(CodingHarness.RESOLVE).size();
        harness.drive(new HarnessRun(host, task.withWorkspaceDir(s.dir), s, "你自己解决冲突，以 main 为准", new Cancellation()));

        List<Call> after = host.calls(CodingHarness.RESOLVE).subList(before, host.calls(CodingHarness.RESOLVE).size());
        assertThat(after).isNotEmpty().allMatch(c -> c.prompt().contains("你自己解决冲突，以 main 为准"));
        assertThat(host.status).isEqualTo(TaskStatus.DONE);
        assertThat(Files.readString(repo.resolve("shared.txt"))).isEqualTo("main\nhi\n");
    }

    @Test
    void theUsersOwnChangesInTheWayStopTheMergeUntouchedAndTheSameStopIsToldOnce() throws Exception {
        Path repo = sharedRepo();
        CodingHarness harness = new CodingHarness(60);
        Task task = task("t-0205-aaaa", repo, "改 shared.txt");
        Host host = new Host("shared.txt");
        CodingState s = harness.start(task, (String) null);
        harness.drive(new HarnessRun(host, task, s, null, new Cancellation()));
        Files.writeString(repo.resolve("shared.txt"), "my local edit\n"); // uncommitted, the same file the task changes
        String status = git(repo, "status", "--porcelain");
        harness.drive(new HarnessRun(host, task.withWorkspaceDir(s.dir), s, "确认规格", new Cancellation()));

        assertThat(host.status).isEqualTo(TaskStatus.NEEDS_CONFIRMATION);
        assertThat(s.waitingOn).isEqualTo(CodingHarness.DELIVER);
        int asks = host.asks.size();
        assertThat(host.asks.get(asks - 1)).contains("未提交的改动");
        assertThat(Files.readString(repo.resolve("shared.txt"))).isEqualTo("my local edit\n");
        assertThat(git(repo, "status", "--porcelain")).isEqualTo(status);
        assertThat(git(repo, "stash", "list")).isEmpty();

        // "Continue" with nothing changed: the same stop, said again so the reply isn't met with silence.
        harness.drive(new HarnessRun(host, task.withWorkspaceDir(s.dir), s, "继续", new Cancellation()));
        assertThat(host.status).isEqualTo(TaskStatus.NEEDS_CONFIRMATION);
        assertThat(host.asks).hasSize(asks + 1);
        assertThat(host.asks.get(asks)).contains("还是没成功", "未提交的改动");
        assertThat(Files.readString(repo.resolve("shared.txt"))).isEqualTo("my local edit\n");

        // Another reason: the checkout moved to another branch.
        git(repo, "checkout", "-q", "--", "shared.txt");
        git(repo, "checkout", "-q", "-b", "other");
        harness.drive(new HarnessRun(host, task.withWorkspaceDir(s.dir), s, "继续", new Cancellation()));
        assertThat(host.asks).hasSize(asks + 2);
        assertThat(host.asks.get(asks + 1)).contains("分支 other").doesNotContain("还是没成功");
        assertThat(host.repeats.get(host.repeats.size() - 1)).isFalse();

        git(repo, "checkout", "-q", "main");
        harness.drive(new HarnessRun(host, task.withWorkspaceDir(s.dir), s, "继续", new Cancellation()));
        assertThat(host.status).isEqualTo(TaskStatus.DONE);
        assertThat(Files.readString(repo.resolve("shared.txt"))).isEqualTo("hi\n");
    }

    @Test
    void onlyAPlainYesApprovesANoOrAChangeNeverDoes() {
        for (String yes : List.of("确认", "确认规格", "确认交付", "继续", "好的，继续", "可以，开始吧！", "没问题", "同意", "OK", "lgtm",
                "确认，按你的方案继续执行。", "Confirmed. Go ahead as you proposed.")) { // the last two are the page's button
            assertThat(CodingPrompts.approves(yes)).as(yes).isTrue();
        }
        for (String no : List.of("不同意", "不确认", "不可以", "先不要开始", "可以改一下第2条", "确认，但第3条去掉", "确认了吗？", "别继续",
                "not ok", "don't approve", "只放开删除，仓库限制保留", "方案", "")) {
            assertThat(CodingPrompts.approves(no)).as(no).isFalse();
        }
        assertThat(CodingPrompts.approves(null)).isFalse();
    }

    @Test
    void aNoAtTheSpecRewritesItInsteadOfStartingDevelopment() throws Exception {
        Path repo = repo();
        CodingHarness harness = new CodingHarness(60);
        Host host = new Host("n.txt");
        Task task = task("t-0301-aaaa", repo, "加 n.txt");
        CodingState s = harness.start(task, (String) null);
        harness.drive(new HarnessRun(host, task, s, null, new Cancellation()));

        harness.drive(new HarnessRun(host, task.withWorkspaceDir(s.dir), s, "不同意", new Cancellation()));

        assertThat(host.status).isEqualTo(TaskStatus.NEEDS_CONFIRMATION);
        assertThat(s.waitingOn).isEqualTo(CodingHarness.SPEC);
        assertThat(host.calls(CodingHarness.SPEC).get(1).prompt()).contains("不同意");
        assertThat(host.calls(CodingHarness.DEVELOP)).isEmpty();
    }

    @Test
    void aReplyAtDeliveryThatDoesNotSayGoOnMergesNothing() throws Exception {
        Path repo = sharedRepo();
        CodingHarness harness = new CodingHarness(60);
        Task task = task("t-0302-aaaa", repo, "改 shared.txt");
        Host host = new Host("shared.txt");
        CodingState s = harness.start(task, (String) null);
        harness.drive(new HarnessRun(host, task, s, null, new Cancellation()));
        Files.writeString(repo.resolve("shared.txt"), "my local edit\n");
        harness.drive(new HarnessRun(host, task.withWorkspaceDir(s.dir), s, "确认规格", new Cancellation()));
        assertThat(s.waitingOn).isEqualTo(CodingHarness.DELIVER);
        git(repo, "checkout", "-q", "--", "shared.txt"); // nothing in the way any more: going on would merge
        String tip = git(repo, "rev-parse", "main");

        List<String> replies = List.of("先不要合并", "不要继续", "为什么要合并？", "改动里有什么", "等我看一下");
        List<String> said = List.of("好，先不合并。", "明白，停在这里。", "可以合并，但现在先不动。", "改动是 shared.txt。", "好，等你。");
        for (int i = 0; i < replies.size(); i++) {
            host.deliveryReplies.add(said.get(i));
            harness.drive(new HarnessRun(host, task.withWorkspaceDir(s.dir), s, replies.get(i), new Cancellation()));
            assertThat(host.status).as(replies.get(i)).isEqualTo(TaskStatus.NEEDS_CONFIRMATION);
            assertThat(s.waitingOn).isEqualTo(CodingHarness.DELIVER);
            // the agent answered the user; the platform showed what it said, and nothing moved on
            assertThat(host.told.get(host.told.size() - 1)).as(replies.get(i)).contains(said.get(i));
            assertThat(git(repo, "rev-parse", "main")).isEqualTo(tip);
            assertThat(s.conflictHint).isNull(); // not taken for an instruction either
        }

        // "继续": the agent calls coding_continue and the delivery goes on.
        harness.drive(new HarnessRun(host, task.withWorkspaceDir(s.dir), s, "继续", new Cancellation()));
        assertThat(host.status).isEqualTo(TaskStatus.DONE);
        // one reply at the spec stop, the five above, and the "继续" that delivered
        assertThat(host.calls(CodingHarness.REPLY)).hasSize(replies.size() + 2);
        assertThat(Files.readString(repo.resolve("shared.txt"))).isEqualTo("hi\n");
    }

    @Test
    void theUserCanNameAnotherBranchToMergeInto() throws Exception {
        Path repo = sharedRepo();
        CodingHarness harness = new CodingHarness(60);
        Task task = task("t-0303-aaaa", repo, "改 shared.txt");
        Host host = new Host("shared.txt");
        CodingState s = harness.start(task, (String) null);
        harness.drive(new HarnessRun(host, task, s, null, new Cancellation()));
        Files.writeString(repo.resolve("shared.txt"), "my local edit\n"); // stops the merge, so delivery waits for a word
        harness.drive(new HarnessRun(host, task.withWorkspaceDir(s.dir), s, "确认规格", new Cancellation()));
        assertThat(s.waitingOn).isEqualTo(CodingHarness.DELIVER);
        String mainTip = git(repo, "rev-parse", "main");
        git(repo, "checkout", "-q", "-b", "dev-9"); // the user moved to another branch meanwhile
        git(repo, "checkout", "-q", "--", "shared.txt"); // and cleared what was in the way

        host.deliveryReplies.add("好，合并到 dev-9。\nACTION: MERGE dev-9");
        harness.drive(new HarnessRun(host, task.withWorkspaceDir(s.dir), s, "合并到 dev-9", new Cancellation()));

        assertThat(host.status).isEqualTo(TaskStatus.DONE);
        assertThat(s.deliveryTarget).isEqualTo("dev-9");
        assertThat(git(repo, "rev-parse", "--abbrev-ref", "HEAD")).isEqualTo("dev-9");
        assertThat(Files.readString(repo.resolve("shared.txt"))).isEqualTo("hi\n");
        assertThat(git(repo, "rev-parse", "main")).isEqualTo(mainTip); // main is untouched
    }

    @Test
    void mergingIntoAnotherBranchReplaysOnlyThisTasksCommitNotTheBaseBranchsOwnCommits() throws Exception {
        Path repo = sharedRepo();
        // Another branch that moved on its own, and a base-branch commit that branch doesn't have: a plain
        // `git rebase dev-20` would replay that commit too.
        git(repo, "checkout", "-q", "-b", "dev-20");
        Files.writeString(repo.resolve("dev20.txt"), "dev-20\n");
        git(repo, "add", "-A");
        git(repo, "commit", "-q", "-m", "dev-20 own commit");
        git(repo, "checkout", "-q", "main");
        Files.writeString(repo.resolve("main-only.txt"), "main\n");
        git(repo, "add", "-A");
        git(repo, "commit", "-q", "-m", "main-only commit");

        CodingHarness harness = new CodingHarness(60);
        Task task = task("t-0304-aaaa", repo, "改 shared.txt");
        Host host = new Host("shared.txt");
        CodingState s = harness.start(task, (String) null);
        harness.drive(new HarnessRun(host, task, s, null, new Cancellation()));
        Files.writeString(repo.resolve("shared.txt"), "my local edit\n"); // stops the merge, so delivery waits for a word
        harness.drive(new HarnessRun(host, task.withWorkspaceDir(s.dir), s, "确认规格", new Cancellation()));
        assertThat(s.waitingOn).isEqualTo(CodingHarness.DELIVER);
        git(repo, "checkout", "-q", "dev-20");
        git(repo, "checkout", "-q", "--", "shared.txt");

        host.deliveryReplies.add("好，合并到 dev-20。\nACTION: MERGE dev-20");
        harness.drive(new HarnessRun(host, task.withWorkspaceDir(s.dir), s, "合并到 dev-20", new Cancellation()));

        assertThat(host.status).isEqualTo(TaskStatus.DONE);
        assertThat(s.deliveryTarget).isEqualTo("dev-20");
        assertThat(git(repo, "log", "--format=%s", "dev-20")).contains("dev-20 own commit")
                .doesNotContain("main-only commit");
        assertThat(Files.readString(repo.resolve("shared.txt"))).isEqualTo("hi\n");
    }

    @Test
    void theUserCanTellTheTaskToSkipVerificationAndDeliverAsItIs() throws Exception {
        Path repo = repo();
        CodingHarness harness = new CodingHarness(60);
        Task task = task("t-0402-aaaa", repo, "加 hello.txt");
        Host host = new Host("hello.txt");
        CodingState s = harness.start(task, (String) null);
        harness.drive(new HarnessRun(host, task, s, null, new Cancellation()));
        s.verifyCommands = List.of("false"); // a check this machine can't run
        harness.drive(new HarnessRun(host, task.withWorkspaceDir(s.dir), s, "确认规格", new Cancellation()));
        assertThat(host.status).isEqualTo(TaskStatus.NEEDS_CONFIRMATION);
        assertThat(s.waitingOn).isEqualTo(CodingHarness.VERIFY);

        harness.drive(new HarnessRun(host, task.withWorkspaceDir(s.dir), s, "直接交付，不用验证和审查了", new Cancellation()));

        assertThat(host.status).isEqualTo(TaskStatus.DONE);
        assertThat(s.step(CodingHarness.VERIFY).note).contains("按你的要求直接交付");
        assertThat(s.step(CodingHarness.REVIEW).note).contains("按你的要求直接交付");
        assertThat(Files.readString(repo.resolve("hello.txt"))).isEqualTo("hi\n");
        assertThat(git(repo, "log", "--format=%s", "-1")).isEqualTo("feat(repo): 加 hello.txt");
    }

    @Test
    void aNoAtAConflictLeavesItWhileAnInstructionGoesOn() throws Exception {
        Path repo = sharedRepo();
        CodingHarness harness = new CodingHarness(60);
        Task task = task("t-0303-aaaa", repo, "改 shared.txt");
        Host host = new Host("shared.txt");
        host.resolves.add(dir -> "看了两边。\nCONFLICT: INTENT\n含义互斥。");
        HarnessState s = conflicted(harness, task, host, repo);
        assertThat(s.waitingOn).isEqualTo(CodingHarness.RESOLVE);
        int resolves = host.calls(CodingHarness.RESOLVE).size();

        harness.drive(new HarnessRun(host, task.withWorkspaceDir(s.dir), s, "先别合并", new Cancellation()));
        assertThat(host.status).isEqualTo(TaskStatus.NEEDS_CONFIRMATION);
        assertThat(s.waitingOn).isEqualTo(CodingHarness.RESOLVE);
        assertThat(host.calls(CodingHarness.RESOLVE)).hasSize(resolves);

        // An instruction may well say what not to do.
        harness.drive(new HarnessRun(host, task.withWorkspaceDir(s.dir), s, "保留双方，不要删 main 的那行", new Cancellation()));
        assertThat(host.status).isEqualTo(TaskStatus.DONE);
        assertThat(host.calls(CodingHarness.RESOLVE).get(resolves).prompt()).contains("不要删 main 的那行");
    }

    @Test
    void anApiClientErrorGetsOneFreshConversationThenAsksOnceAndOtherErrorsFailAsBefore() throws Exception {
        Path repo = repo();
        CodingHarness harness = new CodingHarness(60);
        Host host = new Host("n.txt");
        host.specFailures = 3;
        Task task = task("t-0207-aaaa", repo, "加 n.txt");
        CodingState s = harness.start(task, (String) null);
        harness.drive(new HarnessRun(host, task, s, null, new Cancellation()));

        List<Call> specs = host.calls(CodingHarness.SPEC);
        assertThat(specs).hasSize(2);
        assertThat(specs.get(1).conversation()).isNotEqualTo(specs.get(0).conversation());
        assertThat(specs.get(1).first()).isTrue();
        assertThat(host.status).isEqualTo(TaskStatus.NEEDS_CONFIRMATION);
        assertThat(host.asks).hasSize(1);
        assertThat(host.asks.get(0)).contains("400", "换一个模型");

        harness.drive(new HarnessRun(host, task.withWorkspaceDir(s.dir), s, "继续", new Cancellation()));
        assertThat(host.asks).hasSize(2); // the same reason, told again as the answer to the reply
        assertThat(host.asks.get(1)).contains("还是没成功", "400");
        assertThat(host.repeats.get(host.repeats.size() - 1)).isTrue(); // no one is notified twice

        Host flaky = new Host("m.txt");
        flaky.specFailures = 1;
        flaky.failMessage = "API Error: 500 overloaded";
        Task other = task("t-0208-aaaa", repo, "加 m.txt");
        CodingState s2 = harness.start(other, (String) null);
        harness.drive(new HarnessRun(flaky, other, s2, null, new Cancellation()));
        assertThat(flaky.status).isEqualTo(TaskStatus.ERROR);
        assertThat(flaky.calls(CodingHarness.SPEC)).hasSize(1);
    }

    @Test
    void aPlatformStepThatFailedAfterTheModelFinishedIsRetriedWithoutAskingTheModelAgain() throws Exception {
        Path repo = repo();
        CodingHarness harness = new CodingHarness(60);
        Task task = task("t-0210-aaaa", repo, "加 n.txt");
        Host host = new Host("n.txt");
        CodingState s = harness.start(task, (String) null);
        harness.drive(new HarnessRun(host, task, s, null, new Cancellation()));

        // The platform can't write its index: the commit after the model's turn fails. That is the platform's failure,
        // not the model's, so it doesn't ask for a stronger model.
        Path gitDir = Path.of(git(Path.of(s.dir), "rev-parse", "--absolute-git-dir"));
        assertThat(gitDir.toFile().setWritable(false)).isTrue();
        try {
            harness.drive(new HarnessRun(host, task.withWorkspaceDir(s.dir), s, "确认规格", new Cancellation()));
        } finally {
            gitDir.toFile().setWritable(true);
        }
        assertThat(host.status).isEqualTo(TaskStatus.ERROR);
        assertThat(host.escalated).isFalse();
        assertThat(s.platformPending).isNotNull(); // the turn is done; only the platform's commit is left

        harness.drive(new HarnessRun(host, task.withWorkspaceDir(s.dir), s, null, new Cancellation()));

        assertThat(host.status).isEqualTo(TaskStatus.DONE);
        assertThat(host.calls(CodingHarness.DEVELOP)).hasSize(1); // the retry redid the commit, not the model's turn
    }

    @Test
    void aSecondGoOverTheSameResolutionReusesTheVerificationResult() throws Exception {
        Path repo = sharedRepo();
        CodingHarness harness = new CodingHarness(60);
        Task task = task("t-0211-aaaa", repo, "改 shared.txt");
        Host host = new Host("shared.txt");
        host.resolveReviews.add(Host.REVIEW_FAIL); // the first resolution goes back; the fix then changes nothing
        CodingState s = conflicted(harness, task, host, repo);

        assertThat(host.status).isEqualTo(TaskStatus.DONE);
        assertThat(host.notes).anyMatch(n -> n.contains("直接复用上次的结果"));
    }

    @Test
    void aSmallChangeSkipsTheSpecStepAndStillVerifies() throws Exception {
        Path repo = repo();
        CodingHarness harness = new CodingHarness(60);
        Task task = task("t-0212-aaaa", repo, "加 n.txt");
        Host host = new Host("n.txt");
        host.developText = """
                ## 改动点
                - n.txt — 新建，内容是 hi

                ## 验收标准
                1. n.txt 存在
                2. 内容是 hi

                ## 验证命令
                test -f n.txt
                grep -q hi n.txt
                """;
        CodingState s = harness.start(task,
                new com.superagent.plugin.api.TaskParams(repo.toString(), null, null, null, "small"));
        assertThat(s.small).isTrue();
        assertThat(s.steps).extracting(st -> st.key).doesNotContain(CodingHarness.SPEC);

        harness.drive(new HarnessRun(host, task, s, null, new Cancellation()));

        assertThat(host.status).isEqualTo(TaskStatus.DONE);
        assertThat(host.calls(CodingHarness.SPEC)).isEmpty(); // no separate spec turn
        assertThat(host.calls(CodingHarness.DEVELOP)).hasSize(1); // plan and code in one go
        // What the task is, first in the turn: the steps alone leave nothing to do (task #106's stall).
        assertThat(host.calls(CodingHarness.DEVELOP).get(0).prompt()).contains("## 任务", "加 n.txt", "按说明做");
        assertThat(s.criteria).hasSize(2); // checked from the plan, by the platform
        assertThat(s.verifyCommands).isNotEmpty();
    }

    @Test
    void theSpecStepAlsoReadsTheLinkedRequirement() throws Exception {
        Path repo = repo();
        CodingHarness harness = new CodingHarness(60);
        Task task = task("t-0216-aaaa", repo, "加 v.txt");
        Host host = new Host("v.txt");
        host.requirement = "让平台能调用 MCP 工具\n\n在 McpClient 上加 callTool。";
        CodingState s = harness.start(task, new TaskParams(repo.toString(), null, null, null));
        harness.drive(new HarnessRun(host, task, s, null, new Cancellation()));

        assertThat(host.calls(CodingHarness.SPEC).get(0).prompt())
                .contains("## 需求（需求空间里的原文）", "让平台能调用 MCP 工具", "在 McpClient 上加 callTool");
    }

    @Test
    void theRequirementItselfIsReadWhereItLivesNotJustTheCopiedBrief() throws Exception {
        Path repo = repo();
        CodingHarness harness = new CodingHarness(60);
        Task task = task("t-0214-aaaa", repo, "加 o.txt");
        Host host = new Host("o.txt");
        host.requirement = "让平台能调用 MCP 工具\n\n在 McpClient 上加 callTool。";
        host.developText = """
                ## 改动点
                - o.txt — 新建

                ## 验收标准
                1. o.txt 存在

                ## 验证命令
                test -f o.txt
                """;
        CodingState s = harness.start(task,
                new com.superagent.plugin.api.TaskParams(repo.toString(), null, null, null, "small"));
        harness.drive(new HarnessRun(host, task, s, null, new Cancellation()));

        assertThat(host.calls(CodingHarness.DEVELOP).get(0).prompt())
                .contains("## 需求（需求空间里的原文）", "让平台能调用 MCP 工具", "在 McpClient 上加 callTool");
    }

    @Test
    void aTaskWithNothingSayingWhatToDoAsksThePersonInsteadOfGuessing() throws Exception {
        Path repo = repo();
        CodingHarness harness = new CodingHarness(60);
        Task task = new Task("t-0215-aaaa", "取个名字", null, TaskSource.WEB_CHAT, repo.toString(), null, "coding",
                TaskStatus.RUNNING, 0, BigDecimal.ZERO, null, AgentType.CLAUDE, null, "tester", null,
                Instant.now(), Instant.now(), null, Instant.now(), null);
        Host host = new Host("p.txt");
        CodingState s = harness.start(task, (String) null);
        harness.drive(new HarnessRun(host, task, s, null, new Cancellation()));

        assertThat(host.status).isEqualTo(TaskStatus.NEEDS_CONFIRMATION);
        assertThat(host.asks).singleElement().asString().contains("没有说明要做什么");
        assertThat(host.calls).isEmpty(); // no turn spent guessing
        harness.drive(new HarnessRun(host, task, s, "确认", new Cancellation()));
        assertThat(host.calls(CodingHarness.SPEC)).isEmpty();
        assertThat(host.calls(CodingHarness.DEVELOP)).isEmpty();
        assertThat(s.waitingOn).isEqualTo(CodingHarness.INTAKE);
        harness.drive(new HarnessRun(host, task, s, "新增 p.txt，内容为 hi，并验证文件存在", new Cancellation()));
        assertThat(s.supplementedBrief).isEqualTo("新增 p.txt，内容为 hi，并验证文件存在");
        assertThat(CodingState.fromJson(s.toJson()).supplementedBrief).isEqualTo(s.supplementedBrief);
        assertThat(host.calls(CodingHarness.SPEC)).isNotEmpty();
        assertThat(host.calls(CodingHarness.SPEC).get(0).prompt()).contains(s.supplementedBrief);
    }

    @Test
    void proseInTheCommandListIsDroppedAndABrokenCommandAsksInsteadOfLoopingFixes() throws Exception {
        Path repo = repo();
        CodingHarness harness = new CodingHarness(60);
        Task task = task("t-0216-aaaa", repo, "加 q.txt");
        Host host = new Host("q.txt");
        // What the model wrote: the real command, one with an explanation glued to it, and a sentence as a "command".
        host.developText = """
                ## 改动点
                - q.txt — 新建

                ## 验收标准
                1. q.txt 存在

                ## 验证命令
                test -f q.txt
                grep -q hello q.txt`（文件是刚才写进去的，内容 hello，只影响这次检查）
                实现已提交在本地 `f9950948`，插件测试全部通过。
                """;
        CodingState s = harness.start(task,
                new com.superagent.plugin.api.TaskParams(repo.toString(), null, null, null, "small"));
        harness.drive(new HarnessRun(host, task, s, null, new Cancellation()));

        // The prose never became a command; the quoted one is a real command and stays, cut of its explanation.
        assertThat(s.verifyCommands).containsExactly("test -f q.txt", "grep -q hello q.txt");
        assertThat(host.status).isEqualTo(TaskStatus.DONE); // the explanation never ran, so the real commands pass
    }

    @Test
    void aFixRoundThatChangesNothingStopsInsteadOfUsingUpTheRounds() throws Exception {
        Path repo = repo();
        CodingHarness harness = new CodingHarness(60);
        Task task = task("t-0218-aaaa", repo, "加 s.txt");
        Host host = new Host("s.txt");
        host.idleFixes = 1; // one fix round that changes nothing: the same failure a second time
        CodingState s = approved(harness, task, host);

        assertThat(host.status).isEqualTo(TaskStatus.NEEDS_CONFIRMATION);
        assertThat(host.asks).last().asString().contains("和上一轮的失败完全一样");
        assertThat(s.fixBudget).isGreaterThan(0); // it stopped early, not by using the rounds up
        int checksBeforeResume = s.rounds.size();
        harness.drive(new HarnessRun(host, task.withWorkspaceDir(s.dir), s, "继续", new Cancellation()));
        assertThat(host.calls(CodingHarness.VERIFY)).hasSize(2);
        assertThat(s.rounds).hasSizeGreaterThan(checksBeforeResume);
        assertThat(s.rounds.get(s.rounds.size() - 1).passed()).isTrue();
    }

    @Test
    void aCommandThatCannotRunAsksForTheRightOneInsteadOfThreeFakeFixRounds() throws Exception {
        Path repo = repo();
        CodingHarness harness = new CodingHarness(60);
        Task task = task("t-0217-aaaa", repo, "加 r2.txt");
        Host host = new Host("r2.txt");
        host.developText = """
                ## 改动点
                - r2.txt — 新建

                ## 验收标准
                1. r2.txt 存在

                ## 验证命令
                test -f r2.txt
                no-such-tool --check
                """;
        CodingState s = harness.start(task,
                new com.superagent.plugin.api.TaskParams(repo.toString(), null, null, null, "small"));
        harness.drive(new HarnessRun(host, task, s, null, new Cancellation()));

        assertThat(host.status).isEqualTo(TaskStatus.NEEDS_CONFIRMATION);
        assertThat(host.asks).singleElement().asString().contains("验证命令跑不起来", "no-such-tool", "回复正确的验证命令");
        assertThat(host.calls(CodingHarness.VERIFY)).isEmpty(); // no fix round spent on a command that never ran
    }

    @Test
    void aReviewThatComesBackWithoutAVerdictIsAskedAgainInsteadOfInventingWork() throws Exception {
        Path repo = repo();
        CodingHarness harness = new CodingHarness(60);
        Task task = task("t-0213-aaaa", repo, "加 n.txt");
        Host host = new Host("n.txt");
        host.reviews.add("看完了，没什么问题。"); // no VERDICT and no findings: most likely cut short
        CodingState s = harness.start(task, (String) null);
        harness.drive(new HarnessRun(host, task, s, null, new Cancellation()));
        harness.drive(new HarnessRun(host, task.withWorkspaceDir(s.dir), s, "确认规格", new Cancellation()));

        assertThat(host.status).isEqualTo(TaskStatus.DONE);
        List<Call> looks = host.calls(CodingHarness.REVIEW);
        assertThat(looks).hasSize(2); // asked again
        assertThat(looks.get(1).conversation()).isNotEqualTo(looks.get(0).conversation());
        assertThat(looks.get(1).prompt()).contains("没有 `VERDICT` 行");
        assertThat(s.reviews).hasSize(1); // only the usable answer counts
        assertThat(s.reviewedSha).isNull();
    }

    @Test
    void aReviewThatTwiceComesBackWithoutAVerdictStopsForTheUser() throws Exception {
        Path repo = repo();
        CodingHarness harness = new CodingHarness(60);
        Task task = task("t-0214-aaaa", repo, "加 n.txt");
        Host host = new Host("n.txt");
        host.reviews.add("看完了，没什么问题。");
        host.reviews.add("还是没什么问题。");
        CodingState s = harness.start(task, (String) null);
        harness.drive(new HarnessRun(host, task, s, null, new Cancellation()));
        harness.drive(new HarnessRun(host, task.withWorkspaceDir(s.dir), s, "确认规格", new Cancellation()));

        assertThat(host.status).isEqualTo(TaskStatus.NEEDS_CONFIRMATION);
        assertThat(host.asks).anyMatch(a -> a.contains("没有给出可用的结论"));
        assertThat(s.reviews).isEmpty(); // no failed round, no work invented
        assertThat(s.reviewedSha).isNull();
        assertThat(s.findings).isEmpty();
    }

    @Test
    void aReviewThatRunsOutOfItsToolBudgetIsAskedForTheConclusionOnly() throws Exception {
        Path repo = repo();
        CodingHarness harness = new CodingHarness(60);
        Task task = task("t-0215-aaaa", repo, "加 n.txt");
        Host host = new Host("n.txt");
        host.budgetHit = true; // the first review is cut at its budget and says nothing usable
        host.reviews.add("看到一半（没有结论）");
        CodingState s = harness.start(task, (String) null);
        harness.drive(new HarnessRun(host, task, s, null, new Cancellation()));
        harness.drive(new HarnessRun(host, task.withWorkspaceDir(s.dir), s, "确认规格", new Cancellation()));

        assertThat(host.status).isEqualTo(TaskStatus.DONE);
        List<Call> looks = host.calls(CodingHarness.REVIEW);
        assertThat(looks).hasSize(2);
        assertThat(looks.get(1).prompt()).contains("用到了工具调用上限", Workspace.REVIEW_DIFF);
        // The review gets its budget; the retry after it only reads the change and answers.
        assertThat(host.reviewBudgets).containsExactly(CodingHarness.SMALL_REVIEW_TOOLS, CodingHarness.CONCLUDE_TOOLS);
        assertThat(host.notes).anyMatch(n -> n.contains("工具调用上限"));
        assertThat(s.reviews).hasSize(1); // only the usable answer counts
        assertThat(s.reviewedSha).isNull();
    }

    @Test
    void aReviewIsToldToReadTheChangeAndNotToRunCommands() throws Exception {
        Path repo = repo();
        CodingHarness harness = new CodingHarness(60);
        Task task = task("t-0216-aaaa", repo, "加 n.txt");
        Host host = new Host("n.txt");
        CodingState s = harness.start(task, (String) null);
        harness.drive(new HarnessRun(host, task, s, null, new Cancellation()));
        harness.drive(new HarnessRun(host, task.withWorkspaceDir(s.dir), s, "确认规格", new Cancellation()));

        String prompt = host.calls(CodingHarness.REVIEW).get(0).prompt();
        assertThat(prompt).contains("不要跑 git", "一次并行发多个读取", Workspace.REVIEW_DIFF);
        // A one-file change is reviewed from the diff alone: no source files are opened.
        assertThat(prompt).contains("这是小改动").doesNotContain("最多 3 个");
        assertThat(host.reviewBudgets).first().isEqualTo(CodingHarness.SMALL_REVIEW_TOOLS);
    }

    @Test
    void aSmallChangeUsesTheCheapestIndependentChecker() throws Exception {
        Path repo = repo();
        CodingHarness harness = new CodingHarness(60);
        Task task = task("t-0217-aaaa", repo, "加 o.txt");
        Host host = new Host("o.txt");
        host.checker = new HarnessHost.Model("cheap-checker", "claude");
        host.reviewerModel = "strong-reviewer";
        CodingState s = harness.start(task, (String) null);
        harness.drive(new HarnessRun(host, task, s, null, new Cancellation()));
        harness.drive(new HarnessRun(host, task.withWorkspaceDir(s.dir), s, "确认规格", new Cancellation()));

        assertThat(host.calls(CodingHarness.REVIEW)).singleElement().extracting(Call::model).isEqualTo("cheap-checker");
        assertThat(host.notes).anyMatch(n -> n.contains("小改动审查用便宜模型：cheap-checker"));
    }

    @Test
    void aReplyToAStopAtIntakeOrDevelopIsUsed() throws Exception {
        Path repo = repo();
        CodingHarness harness = new CodingHarness(60);
        Host host = new Host("n.txt");
        host.idleDevelops = 1;
        Task task = task("t-0206-aaaa", (String) null, "加 n.txt");
        CodingState s = harness.start(task, (String) null);
        harness.drive(new HarnessRun(host, task, s, null, new Cancellation()));
        assertThat(s.waitingOn).isEqualTo(CodingHarness.INTAKE);

        harness.drive(new HarnessRun(host, task, s, "代码在 " + repo + "，用这个", new Cancellation()));
        assertThat(s.waitingOn).isEqualTo(CodingHarness.SPEC);
        assertThat(s.repoRoot).isEqualTo(repo.toRealPath().toString());

        harness.drive(new HarnessRun(host, task.withWorkspaceDir(s.dir), s, "确认规格", new Cancellation()));
        assertThat(s.waitingOn).isEqualTo(CodingHarness.DEVELOP);
        harness.drive(new HarnessRun(host, task.withWorkspaceDir(s.dir), s, "请新建 n.txt，内容写 hi", new Cancellation()));
        List<Call> develops = host.calls(CodingHarness.DEVELOP);
        assertThat(develops.get(develops.size() - 1).prompt()).contains("请新建 n.txt，内容写 hi");
        assertThat(host.status).isEqualTo(TaskStatus.DONE);
    }

    private Path sharedRepo(Path dir) throws Exception {
        Path repo = repo(dir);
        Files.writeString(repo.resolve("shared.txt"), "base\n");
        git(repo, "add", "-A");
        git(repo, "commit", "-q", "-m", "add shared");
        return repo;
    }

    @Test
    void theDevelopPromptAsksForASelfCheckAndKeepsToolOutputShort() {
        CodingState s = new CodingState();
        s.baseBranch = "main";
        s.verifyCommands = List.of("mvn -q test");
        assertThat(CodingPrompts.develop(s)).contains("逐条自查", "交付说明", "mvn -q", "tail -n 80", "不要重复读");
        CodingState.Round r = new CodingState.Round(1, Instant.now(), false,
                List.of(new CodingState.Check("mvn test", 1, 5, "x".repeat(9000) + "BOOM")), null);
        assertThat(CodingPrompts.fixReview(List.of(), "审查", null)).contains("tail -n 80", "不要重复读", "不要顺手重构");
        assertThat(CodingPrompts.fix(s, r)).contains("grep -E", "BOOM").hasSizeLessThan(CodingPrompts.LOG_CHARS + 1500);
    }

    private Path repo() throws Exception {
        return repo(Files.createDirectories(tmp.resolve("project")));
    }

    private Path repo(Path repo) throws Exception {
        git(repo, "init", "-q");
        git(repo, "symbolic-ref", "HEAD", "refs/heads/main");
        Files.writeString(repo.resolve("README.md"), "demo\n");
        git(repo, "add", "-A");
        git(repo, "-c", "user.name=t", "-c", "user.email=t@t", "commit", "-q", "-m", "init");
        git(repo, "config", "user.name", "tester");
        git(repo, "config", "user.email", "tester@example.com");
        return repo;
    }

    private static Task task(String id, Path repo, String title) {
        return task(id, repo.toString(), title);
    }

    private static Task task(String id, String repo, String title) {
        Instant now = Instant.now();
        return new Task(id, title, "按说明做", TaskSource.WEB_CHAT, repo, null, "coding", TaskStatus.RUNNING, 0,
                BigDecimal.ZERO, null, AgentType.CLAUDE, null, "tester", null, now, now, null, now, null);
    }

    private static void module(Path repo, String id, String... deps) throws Exception {
        StringBuilder xml = new StringBuilder("<project><artifactId>" + id + "</artifactId><dependencies>");
        for (String d : deps) {
            xml.append("<dependency><groupId>g</groupId><artifactId>").append(d).append("</artifactId></dependency>");
        }
        Files.createDirectories(repo.resolve(id));
        Files.writeString(repo.resolve(id).resolve("pom.xml"), xml.append("</dependencies></project>"));
    }

    private static String git(Path dir, String... args) throws Exception {
        Git.Result r = new Git(Map.of("PATH", System.getenv("PATH"))).git(dir, args);
        assertThat(r.ok()).as("git %s: %s", String.join(" ", args), r.output()).isTrue();
        return r.out().strip();
    }
}
