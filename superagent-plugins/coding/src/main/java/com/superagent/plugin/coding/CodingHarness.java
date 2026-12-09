package com.superagent.plugin.coding;

import com.superagent.core.task.Task;
import com.superagent.core.task.TaskModelChoice;
import com.superagent.runtime.cli.CliPaths;
import com.superagent.plugin.api.HarnessHost;
import com.superagent.plugin.api.HarnessRun;
import com.superagent.plugin.api.HarnessState;
import com.superagent.plugin.api.HarnessState.Status;
import com.superagent.plugin.api.SettingSpec;
import com.superagent.plugin.api.TaskParams;
import com.superagent.plugin.api.TaskHarness;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.File;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * The coding flow: intake → workspace → spec (the user approves it) → develop → verify (the platform runs the checks;
 * failures go back to the agent, a few rounds at most) → review (the acceptance criteria and must-fix issues) → delivery (squash-merged
 * into the local branch, or pushed with a pull request). When the local branch moved meanwhile and the rebase onto it
 * conflicts, a 「解决冲突」 step goes in before delivery: the developer resolves it in the task's own worktree and the
 * platform judges the result (no markers left, the rebase goes through, the checks, a review of just the resolution).
 *
 * <p>The review runs on another model than the developer's, in a conversation of its own, and lists only bugs and
 * stability risks. Those and unmet criteria go back to the developer, in its own conversation, and the fix is verified
 * and reviewed again, until
 * it passes or the loop stops for the user (see {@link ReviewLoop#stop}). Only what the platform can read decides:
 * exit codes, VERDICT lines, the criteria checked one by one.
 */
@Component
public class CodingHarness implements TaskHarness {

    private static final Logger log = LoggerFactory.getLogger(CodingHarness.class);


    static final String INTAKE = "intake", WORKSPACE = "workspace", SPEC = "spec", DEVELOP = "develop",
            VERIFY = "verify", REVIEW = "review", ACCEPT = "accept", RESOLVE = "resolve", DELIVER = "deliver";
    static final String RESOLVE_REVIEW = "resolve-review";
    /** The turn at the delivery stop where the developer answers the user and names the action (merge where / hold). */
    static final String DELIVERY_CHAT = "交付确认";
    static final int FIX_ROUNDS = 3, RESOLVE_ROUNDS = 2;
    /** Spec entries that may come back without a checkable spec before a person is asked instead of the model again. */
    static final int SPEC_ENTRIES = 2;
    /** Times delivery may go back to resolving (the base branch kept moving under it) before the user is asked. */
    static final int RESOLVE_TIMES = 3;
    /** How many tool calls a review may make before the platform ends the turn and asks for its conclusion. */
    // A conflict review reads the conflicted parts and both sides before it can judge: as much room as a full review.
    // 36: a 15-file change needed a second reviewer session when the first ran out at 24 (a whole extra model session).
    static final int REVIEW_TOOLS = 36, SMALL_REVIEW_TOOLS = 8, RESOLVE_REVIEW_TOOLS = 20, CONCLUDE_TOOLS = 3;
    /** A working develop turn is bounded too: past this it stops exploring and writes what it has. */
    static final int DEVELOP_TOOLS = 80, DEVELOP_CONCLUDE_TOOLS = 12;
    /** A change with no more lines than this is reviewed from the diff alone. */
    static final int SMALL_REVIEW_LINES = 80;

    private final int checkTimeoutSeconds;
    private CliPaths cliPaths; // null in tests: the process PATH as is
    private final PullRequests pullRequests = new PullRequests();

    public CodingHarness(@Value("${superagent.task.coding.check-timeout-seconds:1800}") int checkTimeoutSeconds) {
        this.checkTimeoutSeconds = checkTimeoutSeconds;
    }

    @Autowired(required = false)
    void setCliPaths(CliPaths cliPaths) {
        this.cliPaths = cliPaths;
    }

    /** Resolved on first use: the targets tool needs the task module, which needs the plugins themselves. */
    private org.springframework.beans.factory.ObjectProvider<CodingTargetsMcpTools> targets;

    @Autowired(required = false)
    void setTargets(org.springframework.beans.factory.ObjectProvider<CodingTargetsMcpTools> targets) {
        this.targets = targets;
    }

    @Override
    public String kind() {
        return "coding";
    }

    private static CodingState st(HarnessRun run) {
        return (CodingState) run.state();
    }

    // --- as a plugin: how a chat offers it, its settings, its page ---

    static final String REVIEW_MAX_ROUNDS = "review-max-rounds", REVIEW_MAX_SPEND = "review-max-spend";
    /** Until an admin sets otherwise: 12 rounds, $100 — a task that goes round its review loop this long is worth the money. */
    static final int REVIEW_ROUNDS_DEFAULT = 12;
    static final double REVIEW_SPEND_DEFAULT = 100;

    @Override
    public String label() {
        return "编码";
    }

    @Override
    public String description() {
        return "coding = 在一个代码仓库里写或改代码（要给 repo），平台在单独的工作区里按「需求 → 环境 → 规格（用户确认）→ 开发 → "
                + "验证（平台自己跑命令，失败自动修）→ 独立审查 → 交付」执行，做完推送分支并开 PR（代码在 git 仓库地址上，本机仓库要等「我的电脑」上线）；"
                + "1–2 个文件的小改可以传 size=small，跳过规格一步，开发时先给出改动点和验证命令";
    }

    @Override
    public String confirmTable() {
        return """
                任务类型是编码时，表格换成下面这样（不列「交付物」「验收标准」：任务建好后会先写一份规格，验收标准和验证命令在那里请用户确认）：
                | 任务标题 | … | … |
                | 任务类型 | ✅ 已确定 | 编码 |
                %s| 要做什么 | … | 一两句话的目标和范围 |
                | 代码位置 | … | git 仓库地址（https://…）；本机仓库要等「我的电脑」上线 |
                | 分支 | … | 从哪个分支开始；不填＝远程默认分支 |
                | 交付方式 | … | 推送新分支并开 PR |
                | 资料 | … | 需求文档等链接；没有就写「无」 |
                | 依赖 | … | 要等哪个任务完成才开始（任务名和 id）、为什么等；不用等就写「无」 |
                编码任务的「下一步」可以给多个可选回复，例如：👉 下一步：回复「确认」或「确认，分支用 develop」（每个都会变成按钮，最多 3 个）。
                改动大小你自己判断就行，不列进表格、也不要问用户：1–2 个文件、不碰公共接口/数据结构/迁移/并发就是小改，建任务传 size=small（流程会跳过规格一步，开发时先给出改动点和验证命令）；拿不准或范围更大就走常规。
                建任务时平台会先检查代码位置、分支和授权；检查不过不会创建，把原因告诉用户并更新表格。
                """;
    }

    @Override
    public String confirmGuide() {
        return """
                列编码任务的表格前先调用 coding_targets，看哪些目录能用、有哪些仓库、用户最近用过什么、授权了哪些平台：代码位置只能填允许的目录下的仓库或远程地址；
                用户没说清时，推荐最近用过的或最像的那个，并在「可选项」里列出其他候选；远程仓库要开 PR 而用户没授权对应平台时，标 ❓ 并说明先去「连接」页授权。
                你在项目里时，优先用项目配置的仓库；一个任务只改一个仓库，要改多个仓库就拆成每个仓库一个任务。
                """;
    }

    @Override
    public List<String> chatTools() {
        return CodingTargetsMcpTools.TOOLS;
    }

    @Override
    public boolean claims(TaskParams params) {
        return params.repo() != null && !params.repo().isBlank();
    }

    @Override
    public String modelHint() {
        return "编码任务（要改代码、跑命令、验证）";
    }

    @Override
    public boolean writesForPeople() {
        return false;
    }

    @Override
    public List<SettingSpec> settings() {
        return List.of(
                SettingSpec.integer(REVIEW_MAX_ROUNDS, "审查最多几轮",
                        "编码任务由另一个模型审查，发现 bug 就交回开发模型修复，直到通过。超过这里的轮数或花费到上限就停下来问你。", 12, 1, 40),
                SettingSpec.decimal(REVIEW_MAX_SPEND, "花费上限（美元）", "一个编码任务的审查循环最多花到多少钱就停下来问你。", 100, 1, 2000));
    }

    @Override
    public Class<? extends HarnessState> stateType() {
        return CodingState.class;
    }

    @Override
    public Map<String, Object> view(HarnessState state) {
        return CodingViews.view((CodingState) state);
    }

    @Override
    public String part(HarnessState state, String name, String arg) {
        return "diff".equals(name) ? CodingViews.diff((CodingState) state, arg) : null;
    }

    @Override
    public java.util.Map<String, String> parts(HarnessState state) {
        return state instanceof CodingState coding ? java.util.Map.copyOf(coding.patches) : java.util.Map.of();
    }

    @Override
    public HarnessState withParts(HarnessState state, java.util.Map<String, String> parts) {
        if (state instanceof CodingState coding && parts != null) {
            coding.patches.putAll(parts);
        }
        return state;
    }

    @Override
    public String script() {
        return "plugins/coding.js";
    }

    @Override
    public boolean awaitIdle(long millis) {
        try {
            return MergeGuard.awaitIdle(java.time.Duration.ofMillis(millis));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    static ReviewLoop.Limits reviewLimits(HarnessHost host) {
        return new ReviewLoop.Limits((int) number(host.setting("coding", REVIEW_MAX_ROUNDS), REVIEW_ROUNDS_DEFAULT),
                number(host.setting("coding", REVIEW_MAX_SPEND), REVIEW_SPEND_DEFAULT));
    }

    private static double number(String v, double fallback) {
        try {
            return v == null || v.isBlank() ? fallback : Double.parseDouble(v.strip());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    @Override
    public CodingState start(Task task, String delivery) {
        return start(task, new com.superagent.plugin.api.TaskParams(task.repo(), task.branch(), delivery, null, null));
    }

    @Override
    public CodingState start(Task task, com.superagent.plugin.api.TaskParams params) {
        CodingState s = new CodingState();
        s.harness = kind();
        s.small = "small".equalsIgnoreCase(params.size() == null ? "" : params.size().strip());
        s.steps = new ArrayList<>(List.of(new HarnessState.Step(INTAKE, "需求"), new HarnessState.Step(WORKSPACE, "环境")));
        if (!s.small) {
            s.steps.add(new HarnessState.Step(SPEC, "规格"));
        }
        s.steps.addAll(List.of(new HarnessState.Step(DEVELOP, "开发"), new HarnessState.Step(VERIFY, "验证"),
                new HarnessState.Step(REVIEW, "审查"), new HarnessState.Step(DELIVER, "交付")));
        s.repo = task.repo() == null ? null : task.repo().strip();
        s.mode = Workspace.isRemote(s.repo) ? "remote" : "local";
        s.delivery = delivery(params.delivery(), s.mode);
        return s;
    }

    private static String delivery(String asked, String mode) {
        return asked != null && asked.equalsIgnoreCase("pr") ? "pr"
                : asked != null && asked.equalsIgnoreCase("merge") ? "merge"
                : mode.equals("remote") ? "pr" : "merge";
    }

    @Override
    public void afterRestart(Task task, HarnessState saved, HarnessHost host) {
        CodingState state = (CodingState) saved;
        HarnessState.Step step = state.current();
        if (step == null || !step.key.equals(DELIVER) || unreachable(host, task, state) != null) {
            return; // only a delivery touches the user's repository
        }
        new MergeRecovery(new Git(env())).repair(state).forEach(problem -> host.tell(task, problem));
    }

    @Override
    public void drive(HarnessRun run) {
        CodingState s = st(run);
        String reply = run.reply();
        Workspace ws = new Workspace(new Git(env()));
        while (!run.settled()) {
            HarnessState.Step step = s.current();
            if (step == null) {
                run.finish(output(run.task(), s));
                return;
            }
            if (run.cancelled()) {
                run.stopped(step);
                return;
            }
            String answer = reply != null && step.key.equals(s.waitingOn) ? reply : null;
            reply = null; // a reply answers the step that asked, once
            String unreachable = step.key.equals(INTAKE) ? null : unreachable(run.host(), run.task(), s);
            if (unreachable != null) {
                run.fail(step, unreachable, false);
                continue;
            }
            try {
                if (!step.key.equals(INTAKE) && !step.key.equals(WORKSPACE)) {
                    carryOnElsewhereIfGone(run, ws, s);
                }
                switch (step.key) {
                    case INTAKE -> intake(run, step, ws, answer);
                    case WORKSPACE -> workspace(run, step, ws);
                    case SPEC -> spec(run, step, answer);
                    case DEVELOP -> develop(run, step, ws, answer);
                    case VERIFY -> verify(run, step, ws, answer);
                    case REVIEW -> review(run, step, ws, answer);
                    case ACCEPT -> run.done(step, "验收已并入审查"); // a task started before the two were merged
                    case RESOLVE -> resolve(run, step, ws, answer);
                    case DELIVER -> deliver(run, step, ws, answer);
                    default -> throw new IllegalStateException("Unknown step " + step.key);
                }
            } catch (IllegalArgumentException e) {
                run.waitFor(step, e.getMessage()); // something the user can fix (a path, a branch, a token)
            } catch (RuntimeException | IOException e) {
                log.warn("task {}: coding step {} failed", run.task().id(), step.key, e);
                if (com.superagent.plugin.api.ApiErrors.isClientError(e.getMessage())) {
                    // The API refuses this conversation, so resuming it (or a dearer model) fails the same way.
                    if (!step.key.equals(s.rerunStep)) {
                        s.rerunStep = step.key;
                        s.conversation = UUID.randomUUID().toString();
                        s.conversationStarted = false;
                        run.note(step.name + "这一步被 API 拒绝（400），在新会话里重跑一次：" + e.getMessage());
                        run.save();
                        continue;
                    }
                    run.waitFor(step, step.name + "这一步被 API 拒绝（400），换新会话重跑后仍是同样的错误：" + e.getMessage()
                            + "\n\n重试不会改变结果。可以在设置里换一个模型，或检查任务说明后回复「继续」再试");
                    continue;
                }
                run.fail(step, step.name + "这一步出错：" + e.getMessage(), !platformFailure(e));
            }
        }
    }

    /**
     * Whether the task's repository can still be reached: a local one only where the host gives a machine holding it
     * (the shared Workers don't: v0.4 §8; employees' own computers will). A remote one always.
     */
    /** Why no machine can reach the task's local repository now (said as it is: a directory not allowed, …); null: one can. */
    private static String unreachable(HarnessHost host, com.superagent.core.task.Task task, CodingState s) {
        if (!"local".equals(s.mode)) {
            return null;
        }
        try {
            host.codeMachine(task, s.repo);
            return null;
        } catch (com.superagent.core.error.BusyException e) {
            return null; // its computer is offline or in use: the task waits for it (the scheduler queues it)
        } catch (IllegalArgumentException e) {
            return "这个任务的本机仓库现在用不了：" + e.getMessage();
        }
    }

    /**
     * The machine the task's code is on, chosen once (the company's setting; a repository path must be on it); the
     * code directories allowed there.
     */
    private static List<Path> place(HarnessHost host, com.superagent.core.task.Task task, CodingState s) {
        if (s.workRoot == null) { // where it started is where it stays: its worktree and branch are there
            HarnessHost.CodeMachine m = host.codeMachine(task, s.mode.equals("local") ? s.repo : null);
            s.machine = m.worker();
            s.machineName = m.name();
            s.workRoot = m.workRoot();
            s.codeRoots = new ArrayList<>(m.codeRoots().stream().map(Path::toString).toList());
        }
        return s.codeRoots.stream().map(Path::of).toList();
    }

    @Override
    public void precheck(TaskParams params, String owner, HarnessHost host) {
        String repo = params.repo(), branch = params.branch(), delivery = params.delivery();
        if (repo == null || repo.isBlank()) {
            throw new IllegalArgumentException("编码任务要给代码位置：git 仓库地址（https://…）");
        }
        CodingState s = new CodingState();
        s.repo = repo.strip();
        s.mode = Workspace.isRemote(s.repo) ? "remote" : "local";
        s.delivery = delivery(delivery, s.mode);
        if (s.mode.equals("local") && s.delivery.equals("pr")) {
            throw new IllegalArgumentException("本地仓库只能「合并回本地分支」交付；要推送并开 PR，请给 git 仓库地址");
        }
        Workspace ws = new Workspace(new Git(env()));
        if (s.mode.equals("local")) {
            HarnessHost.CodeMachine m;
            try {
                m = host.codeMachineFor(owner, s.repo); // only the owner's own computer has it (no shared one does)
            } catch (com.superagent.core.error.BusyException e) {
                return; // their computer is offline: the task waits for it, and its repository is checked there then
            }
            s.machine = m.worker();
            s.workRoot = m.workRoot();
            ws.resolve(s, blank(branch), m.codeRoots());
            return;
        }
        remoteAuth(host, owner, s); // https, and a token this remote may have
        Auth a = remoteToken(host, owner, s);
        pullRequests.reachable(a.connector(), s.repo, a.token(), blank(branch));
    }

    @Override
    public void discard(HarnessState state) {
        new Workspace(new Git(env())).discard((CodingState) state);
    }

    // --- steps ---

    private void intake(HarnessRun run, HarnessState.Step step, Workspace ws, String answer) {
        CodingState s = st(run);
        // Neither the task nor its requirement says what to do: the agent could only guess, so ask the person instead.
        if (blank(run.task().brief()) == null && requirement(run) == null) {
            run.waitFor(step, "这个任务没有说明要做什么（也没有关联需求），平台不会让 Agent 猜。"
                    + "\n\n👉 下一步：回复要做成什么、怎样算做完");
            return;
        }
        String given = answer == null ? null : repoIn(answer);
        if (given != null && !given.equals(s.repo)) { // the user said where the code is
            List<String> own = run.host().projectRepos(run.task());
            if (own != null && own.stream().noneMatch(r -> sameRepo(r, given))) {
                run.waitFor(step, "这个任务属于项目，只能用项目登记的仓库，不能用 " + given + "。项目的仓库："
                        + (own.isEmpty() ? "还没有登记，请项目负责人先在项目里添加" : String.join("、", own))
                        + "\n\n👉 下一步：回复要用哪一个");
                return;
            }
            s.repo = given;
            s.mode = Workspace.isRemote(given) ? "remote" : "local";
            s.delivery = delivery(null, s.mode);
        } else if (answer != null && s.mode.equals("local") && s.delivery.equals("pr")) {
            s.delivery = "merge";
        }
        run.begin(step);
        if (s.repo == null || s.repo.isBlank()) {
            throw new IllegalArgumentException("编码任务需要代码位置：git 仓库地址（https://…）。回复里告诉我在哪");
        }
        if (s.mode.equals("local") && s.delivery.equals("pr")) {
            throw new IllegalArgumentException("本地仓库只能「合并回本地分支」交付；要推送并开 PR，请给 git 仓库地址。"
                    + "\n\n👉 下一步：回复「继续」按合并回本地分支做");
        }
        ws.resolve(s, blank(run.task().branch()), place(run.host(), run.task(), s));
        List<String> dirty = ws.localChanges(s);
        String note = s.mode.equals("local")
                ? (s.machine == null ? "本地仓库 " : "Worker 上的仓库 ") + Machines.abs(Path.of(s.repoRoot)) + " · 分支 " + s.baseBranch + " @ " + CodingPrompts.shortSha(s.baseSha)
                : "远程仓库 " + s.repo;
        s.dirtyAtStart = dirty;
        if (!dirty.isEmpty()) {
            run.note("提醒：你的项目里有 " + dirty.size() + " 个未提交的改动（" + String.join("、", dirty.stream().limit(5).toList())
                    + (dirty.size() > 5 ? "…" : "") + "）。任务在单独的工作区里做，看不到这些改动；最后合并时如果碰到同一个文件，会停下来告诉你。");
        }
        run.done(step, note);
    }

    private void workspace(HarnessRun run, HarnessState.Step step, Workspace ws) throws IOException {
        CodingState s = st(run);
        run.begin(step);
        Map<String, String> auth = s.mode.equals("remote") ? remoteAuth(run.host(), run.task().createdBy(), s) : Map.of();
        if (s.workRoot == null) { // a task from before code could go on a Worker
            place(run.host(), run.task(), s);
        }
        Path dir = ws.provision(s, Path.of(s.workRoot), run.task().id(), auth);
        run.workIn(dir.toString());
        if (s.conversation == null) {
            s.conversation = UUID.randomUUID().toString();
            s.conversationStarted = false;
        }
        run.done(step, "分支 " + s.branch + " · 工作区 " + Machines.abs(dir) + (s.machine == null ? "" : "（在 Worker 上）"));
    }

    private void spec(HarnessRun run, HarnessState.Step step, String answer) {
        CodingState s = st(run);
        if (answer != null && s.spec != null && CodingPrompts.approves(answer)) {
            s.specApproved = true;
            run.note("规格已确认，开始开发");
            run.done(step, "已确认");
            return;
        }
        boolean content = answer != null && CodingPrompts.contentful(answer);
        if (content) {
            s.specEntries = 0; // a person is steering again: count afresh
        } else if (answer != null) {
            run.note("回复里没有补充内容（「" + firstLine(answer) + "」），按缺少的格式重来");
        }
        if (s.specEntries >= SPEC_ENTRIES) {
            // The model has failed the format check twice: another go would repeat it, so ask the person instead.
            run.waitFor(step, "规格连续 " + s.specEntries + " 次缺少可检查的「验收标准」或「验证命令」，平台不再自动重写。"
                    + "\n\n👉 下一步：直接回复这两节（要达到什么效果、用什么命令验证），或者说明哪里写不出来",
                    com.superagent.core.advancement.WaitKind.BLOCKED, null);
            return;
        }
        run.begin(step);
        HarnessHost.Model plan = plannerModel(run);
        if (plan != null && s.spec == null) {
            run.note("规格用便宜模型写：" + plan.model() + "（开发仍用 " + run.task().model() + "）");
        }
        // A bare "go ahead" is no revision: passing it on only pollutes the next try.
        String before = handedIn(run, CodingSubmitMcpTools.SPEC_NOTE);
        HarnessHost.Turn turn = specTurn(run, plan,
                CodingPrompts.spec(run.task().title(), run.task().brief(), s, content ? answer : null));
        if (turn.cancelled()) {
            run.stopped(step);
            return;
        }
        CodingPrompts.Spec spec = CodingPrompts.parseSpec(handedIn(run, CodingSubmitMcpTools.SPEC_NOTE, before, turn.text()));
        if (!spec.usable()) {
            before = handedIn(run, CodingSubmitMcpTools.SPEC_NOTE);
            turn = specTurn(run, plan, CodingPrompts.specRetry(spec));
            if (turn.cancelled()) {
                run.stopped(step);
                return;
            }
            String retry = handedIn(run, CodingSubmitMcpTools.SPEC_NOTE, before, turn.text());
            // The retry gives only what was missing, or the whole spec again: whichever reads as a whole spec.
            CodingPrompts.Spec first = spec;
            spec = java.util.stream.Stream.of(retry, first.text() + "\n\n" + retry)
                    .map(CodingPrompts::parseSpec).filter(CodingPrompts.Spec::usable).findFirst()
                    .orElseGet(() -> CodingPrompts.parseSpec(retry));
        }
        if (!spec.usable()) {
            s.specEntries++; // this entry came back without a checkable spec; past the cap the person is asked instead
            run.save();
            throw new IllegalArgumentException("规格里没有可检查的验收标准或验证命令。回复补充一下要达到什么效果、用什么命令验证");
        }
        s.specEntries = 0; // a usable spec: the count starts over for any later revision
        s.spec = spec.text();
        s.criteria = spec.criteria().stream().map(c -> new HarnessState.Criterion(c, false, null)).toList();
        VerifyCommands.Merged merged = VerifyCommands.merge(spec.commands(), Path.of(s.dir));
        s.verifyCommands = merged.commands();
        if (!merged.dropped().isEmpty()) {
            s.spec = s.spec + "\n\n已合并：" + String.join("；", merged.dropped());
        }
        s.specApproved = false;
        boolean settled = !s.spec.contains("待定") && !s.spec.contains("❓") && !s.spec.contains("不确定");
        // The model check costs a call, so the gate runs it only once everything else is in order.
        java.util.function.Supplier<Boolean> aligned = () -> settled && specMatchesPrd(run);
        if (run.host().proxyConfirm(run.task(), com.superagent.core.proxyconfirm.ConfirmType.CODING_SPEC,
                Map.of("criteria", s.criteria.size(), "commands", s.verifyCommands.size(), "prdAligned", aligned))) {
            s.specApproved = true;
            run.note("规格已由 SuperAgent 按你的规则代确认，开始开发");
            run.done(step, "已代确认");
            return;
        }
        run.waitFor(step, specSummary(s), com.superagent.core.advancement.WaitKind.CONFIRM_PLAN, null);
    }

    /** A cheaper, independent model reads the task's PRD (its brief) and the spec; anything but a clear "ALIGNED" counts as unsure. */
    private static boolean specMatchesPrd(HarnessRun run) {
        try {
            HarnessHost.Turn t = run.reviewTurn(reviewer(run), "对照下面的 PRD（任务说明）和规格，判断规格的验收标准是否覆盖 PRD 的全部要求、没有与 PRD 矛盾或自己添加的范围。"
                    + "只回答一行：VERDICT: ALIGNED（完全对得上），或 VERDICT: UNSURE（有缺口、矛盾或拿不准）。\n\n## PRD\n" + run.task().brief()
                    + "\n\n## 规格\n" + st(run).spec, UUID.randomUUID().toString(), "规格核对");
            return !t.cancelled() && t.text() != null && t.text().contains("VERDICT: ALIGNED") && !t.text().contains("UNSURE");
        } catch (RuntimeException e) {
            return false;
        }
    }

    private void develop(HarnessRun run, HarnessState.Step step, Workspace ws, String answer) {
        CodingState s = st(run);
        // The platform's own work can fail after the model's turn is done (the commit); a retry then redoes only that,
        // not the turn and its tokens.
        boolean platformOnly = s.platformPending != null && (answer == null || CodingPrompts.approves(answer));
        String lastFailure = step.status == Status.FAILED ? step.note : null;
        run.begin(step);
        String text;
        if (platformOnly) {
            run.note("开发的内容上次已经写完，这次只重做平台的" + s.platformPending + "，不让模型重做");
            text = s.handoff == null ? "" : s.handoff;
        } else {
            String extra = answer == null || CodingPrompts.approves(answer) ? "" : "\n用户的补充（照这个做）：\n" + answer + "\n";
            String before = handedIn(run, CodingSubmitMcpTools.DELIVERY_NOTE);
            HarnessHost.Turn turn = turn(run,
                    (s.small
                            ? CodingPrompts.developSmall(s, run.task().title(), run.task().brief(), requirement(run), lastFailure)
                            : CodingPrompts.develop(s, run.task().title(), run.task().brief(), requirement(run), lastFailure))
                            + extra,
                    DEVELOP);
            if (turn.hitBudget()) {
                // Stop the exploration and make it write: a second, short turn in the same conversation.
                run.note("开发用到了工具调用上限（" + DEVELOP_TOOLS + " 次），先停下来让它直接改");
                turn = run.workOn(null, CodingPrompts.developConclude(), s.conversation, false,
                        DEVELOP + "·收尾", DEVELOP_CONCLUDE_TOOLS);
            }
            if (turn.cancelled()) {
                run.stopped(step);
                return;
            }
            text = turn.text();
            if (s.small) {
                text = planForSmallChange(run, s, step, text, extra);
                if (text == null) {
                    return; // stopped while asking for the plan
                }
            }
            s.handoff = handedIn(run, CodingSubmitMcpTools.DELIVERY_NOTE, before, text);
            s.platformPending = "提交改动";
            run.save();
        }
        ws.commitAll(s, "开发：" + run.task().title());
        ws.recordChanges(s);
        checkpoint(run, ws, s);
        if (s.files.isEmpty()) {
            s.platformPending = null;
            // The agent's own words say why (a refused write, a missing path); without them the person only sees "nothing changed".
            throw new IllegalArgumentException("开发这一步没有改任何文件。回复说明还缺什么，或补充要改的地方"
                    + (text == null || text.isBlank() ? "" : "\n\nAgent 的说法：\n" + Git.tail(text, 600)));
        }
        s.platformPending = null;
        resetFrom(s, VERIFY);
        run.done(step, s.files.size() + " 个文件 · " + firstLine(text));
    }

    /**
     * A small change has no spec step: the plan (what it touches, the acceptance criteria, the verify commands) is the
     * opening of the develop answer. It must be usable — the platform checks from it and nothing else; a second turn
     * asks for the missing part. Null: stopped while asking.
     */
    private String planForSmallChange(HarnessRun run, CodingState s, HarnessState.Step step, String text, String extra) {
        CodingPrompts.Spec plan = CodingPrompts.parseSpec(text);
        if (!plan.usable()) {
            HarnessHost.Turn again = turn(run, CodingPrompts.planRetry() + extra, DEVELOP);
            if (again.cancelled()) {
                run.stopped(step);
                return null;
            }
            text = again.text();
            plan = CodingPrompts.parseSpec(text);
        }
        if (!plan.usable()) {
            throw new IllegalArgumentException("小改也要能检查：回复里先写「改动点」「验收标准」「验证命令」三节，再开始改；"
                    + "现在缺少可核对的标准或命令");
        }
        s.spec = plan.text();
        s.specApproved = true; // a small change has no separate confirmation
        s.criteria = plan.criteria().stream().map(c -> new HarnessState.Criterion(c, false, null)).toList();
        s.verifyCommands = VerifyCommands.merge(plan.commands(), Path.of(s.dir)).commands();
        return text;
    }

    private void verify(HarnessRun run, HarnessState.Step step, Workspace ws, String answer) {
        CodingState s = st(run);
        // A task that planned its commands before the platform learned to tell commands from prose still stores the
        // prose; read them again the way a plan is read now, so an old task heals without anyone retyping them.
        List<String> clean = CodingPrompts.commands(s.verifyCommands);
        if (!clean.equals(s.verifyCommands)) {
            run.note("验证命令里的说明文字已去掉，只跑真正的命令：" + String.join("；", clean));
            s.verifyCommands = clean;
            run.save();
        }
        if (s.verifyCommands.isEmpty()) {
            run.waitFor(step, "这个任务的验证命令里没有一条能执行，先停下来。\n\n👉 下一步：回复正确的验证命令（每行一条）",
                    com.superagent.core.advancement.WaitKind.BLOCKED, null);
            return;
        }
        String hint = answer != null && !CodingPrompts.approves(answer) ? answer : null;
        if (answer != null) {
            s.fixBudget = FIX_ROUNDS; // the user asked for more rounds
        }
        run.begin(step);
        while (true) {
            CodingState.Round round = check(run, s, ws);
            if (round.passed()) {
                run.done(step, "第 " + round.round() + " 轮全部通过");
                return;
            }
            String broken = commandNotRun(round);
            if (broken != null) {
                // The command never ran: a shell it couldn't parse, or a name it doesn't know. Fix rounds can't help.
                s.fixBudget = 0;
                // BLOCKED, not CHECK_EXHAUSTED: another round would run the same broken command; only a person can mend it.
                run.waitFor(step, "验证命令跑不起来：" + broken + "\n\n多半是命令写错了（引号没配对，或者把说明文字当成了命令）。"
                        + "改一下验证命令再继续。\n\n👉 下一步：回复正确的验证命令",
                        com.superagent.core.advancement.WaitKind.BLOCKED, null);
                return;
            }
            String unchanged = unchangedFailure(round, s.rounds);
            if (unchanged != null) {
                // The fix changed nothing the check can see: another round would run the same command to the same end.
                run.waitFor(step, "验证第 " + round.round() + " 轮和上一轮的失败完全一样（" + unchanged + "），修复没有改变结果，先停下来。"
                        + "\n\n👉 下一步：补充提示（比如换个思路、放小范围），或者「继续」再试",
                        com.superagent.core.advancement.WaitKind.CHECK_EXHAUSTED, "继续");
                return;
            }
            if (s.fixBudget <= 0) {
                run.waitFor(step, "验证连续 " + FIX_ROUNDS + " 轮没有通过（最后失败的是 " + failing(round)
                        + "）。可以补充提示，或者停止任务。\n\n👉 下一步：回复「继续」再修 " + FIX_ROUNDS + " 轮",
                        com.superagent.core.advancement.WaitKind.CHECK_EXHAUSTED, "继续");
                return;
            }
            s.fixBudget--;
            run.tell("验证第 " + round.round() + " 轮没通过（" + failing(round) + "），正在自动修复，修完重新验证");
            HarnessHost.Turn turn = fixTurn(run, s, ws, round, hint);
            hint = null;
            if (turn.cancelled()) {
                run.stopped(step);
                return;
            }
            ws.commitAll(s, "修复验证失败（第 " + round.round() + " 轮）");
            ws.recordChanges(s);
            replaceLast(s, new CodingState.Round(round.round(), round.at(), false, round.checks(), firstLine(turn.text())));
            run.save();
        }
    }

    /**
     * A fix round, in the fix conversation: it starts on the task, what changed and what failed, and reads only the code
     * the failure points at, instead of carrying the whole develop step. Later rounds of the same verification go on in
     * it, so it remembers what it already tried.
     */
    private HarnessHost.Turn fixTurn(HarnessRun run, CodingState s, Workspace ws, CodingState.Round round, String hint) {
        boolean first = s.fixConversation == null || !s.fixConversationStarted;
        if (s.fixConversation == null) {
            s.fixConversation = UUID.randomUUID().toString();
        }
        String prompt = (first ? CodingPrompts.fixBrief(run.task().title(), s, ws.stat(s, s.baseSha)) + "\n\n" : "")
                + CodingPrompts.fix(s, round) + (hint == null ? "" : "\n\n用户的提示：" + hint);
        // The first go is on the cheaper fixer model: a failing command points at the file and line. When that didn't
        // fix it, the same conversation continues on the task's own model rather than a third cheaper round.
        HarnessHost.Model model = first ? fixerModel(run) : null;
        HarnessHost.Turn t = run.workOn(model, prompt, s.fixConversation, first, VERIFY);
        s.fixConversationStarted = true;
        run.save();
        return t;
    }

    /** The cheaper model the first fix round runs on; null: the task's own (no cheaper one can run, older hosts, tests). */
    private static HarnessHost.Model fixerModel(HarnessRun run) {
        try {
            HarnessHost.Model m = run.host().fixerModel(run.task());
            if (m != null) {
                run.note("验证失败的修复先用便宜模型：" + m.model() + "（修不好下一轮换回任务自己的模型）");
            }
            return m;
        } catch (RuntimeException e) {
            return null;
        }
    }

    private void review(HarnessRun run, HarnessState.Step step, Workspace ws, String answer) {
        CodingState s = st(run);
        if (answer != null) {
            afterStop(run, step, ws, answer);
            return;
        }
        run.begin(step);
        s.loopRound++;
        List<HarnessState.Finding> previous = lastSentBack(s);
        // A re-review looks at the fixes only: what went back, and what changed since; the rest already passed.
        boolean again = !previous.isEmpty() && s.reviewedSha != null;
        // The change isn't pasted into the prompt (a large one would be cut). Its file list is, and the whole diff is
        // written to the platform's folder for the reviewer to page through, so it doesn't read the files one by one.
        String from = again ? s.reviewedSha : s.baseSha;
        String diffFile = null;
        int diffLines = -1;
        try {
            diffLines = ws.writeReviewDiff(s, from);
            diffFile = Workspace.REVIEW_DIFF;
        } catch (java.io.IOException e) {
            log.warn("task {}: could not write the change for review: {}", run.task().id(), e.getMessage());
        }
        String prompt = CodingPrompts.review(run.task().title(), s, s.loopRound, previous,
                again ? s.reviewedSha : null, ws.stat(s, from), diffFile, diffLines);
        // A review is a bounded look: at most this many tool calls, fewer for a small change. Past it the platform
        // ends the turn and asks once for the conclusion, so exploring the repository can't cost dozens of rounds.
        boolean small = diffLines >= 0 && diffLines <= SMALL_REVIEW_LINES;
        int budget = small ? SMALL_REVIEW_TOOLS : REVIEW_TOOLS;
        Looked look = look(run, ws, prompt, REVIEW, budget, small);
        if (look.turn().cancelled()) {
            run.stopped(step);
            return;
        }
        if (look.turn().hitBudget()) {
            run.note("审查用到了工具调用上限（" + budget + " 次），先停下来要结论");
        }
        // No VERDICT and no findings at all: most likely the answer was cut short (a restart, a timeout). That is not
        // a review that failed — asking again is right; inventing a fix round out of it is not.
        CodingPrompts.Review r = CodingPrompts.parseReview(look.turn().text());
        if (blankReview(look)) {
            if (s.reviewRetry == s.loopRound) {
                run.waitFor(step, "审查连续两轮没有给出可用的结论（没有 VERDICT 行，也没有问题列表），平台没法判断。"
                        + "\n\n👉 下一步：回复「继续」再试一次，或停止任务");
                return;
            }
            s.reviewRetry = s.loopRound;
            String why = look.turn().hitBudget()
                    ? "审查用到了工具调用上限还没给结论" : "审查的回复里没有结论（没有 VERDICT 行，也没有问题）";
            run.note(why + "，换新会话、只读改动重问一次");
            look = look(run, ws, prompt + (look.turn().hitBudget() ? CodingPrompts.concludeNote(diffFile)
                    : CodingPrompts.retryNote()), REVIEW, CONCLUDE_TOOLS, small);
            if (look.turn().cancelled()) {
                run.stopped(step);
                return;
            }
            r = CodingPrompts.parseReview(look.turn().text());
            if (blankReview(look)) {
                run.waitFor(step, "审查连续两轮没有给出可用的结论（没有 VERDICT 行，也没有问题列表），平台没法判断。"
                        + "\n\n👉 下一步：回复「继续」再试一次，或停止任务");
                return;
            }
        }
        s.reviewRetry = 0;
        List<HarnessState.Rebuttal> ruled = rule(s, r.rulings());
        // Only what must be fixed is listed; a stray 「建议」 is dropped rather than shown.
        List<HarnessState.Finding> findings = new ArrayList<>(ReviewLoop.identify(s,
                r.findings().stream().filter(f -> !"low".equals(f.severity())).toList(), previous));
        s.criteria = CodingPrompts.parseCriteria(look.turn().text(), s.criteria);
        for (int i = 0; i < s.criteria.size(); i++) {
            HarnessState.Criterion c = s.criteria.get(i);
            if (!c.met()) {
                String id = "AC" + (i + 1);
                findings.add(new HarnessState.Finding("high", "验收标准 " + (i + 1) + " 没做到：" + c.text(), c.evidence(),
                        s.waived.contains(id) ? "waived" : "open", id));
            }
        }
        // Issues the reviewer agreed to drop don't fail the round, even if its verdict still counted them.
        boolean waivedOnly = findings.stream().anyMatch(f -> "waived".equals(f.state()));
        boolean passed = findings.stream().noneMatch(HarnessState.Finding::blocking) && ("PASS".equals(r.verdict()) || waivedOnly);
        if (!passed && findings.stream().noneMatch(HarnessState.Finding::blocking)) {
            findings.add(new HarnessState.Finding("medium", "审查没有给出 `VERDICT: PASS`（没写 VERDICT 行按不通过算），"
                    + "也没有列出具体问题：请自查规格里的要求是否都做到了", null, "open", "V"));
        }
        s.findings = findings;
        HarnessState.ReviewRound round = record(s, REVIEW, look, r.verdict(), passed, findings, s.criteria, ruled);
        s.reviewedSha = passed ? null : ws.head(s);
        if (passed) {
            run.done(step, "第 " + s.loopRound + " 轮通过：" + s.criteria.stream().filter(HarnessState.Criterion::met).count()
                    + "/" + s.criteria.size() + " 条标准满足 · " + round.model());
            return;
        }
        sendBack(run, step, ws, round, "审查");
    }

    /** A review that didn't pass: stop for the user if a stop rule says so, else back to the developer. */
    private void sendBack(HarnessRun run, HarnessState.Step step, Workspace ws, HarnessState.ReviewRound round, String what) {
        CodingState s = st(run);
        List<HarnessState.Finding> blocking = round.findings().stream().filter(HarnessState.Finding::blocking).toList();
        BigDecimal spent = run.host().spend(run.task()).subtract(BigDecimal.valueOf(s.spendBase));
        String stop = ReviewLoop.stop(s.reviews.subList(Math.min(s.loopBase, s.reviews.size()), s.reviews.size()),
                reviewLimits(run.host()), spent);
        if (stop != null) {
            s.stopReason = stop;
            run.waitFor(step, stopMessage(s, stop, blocking), com.superagent.core.advancement.WaitKind.REVIEW_STOPPED, "继续");
            return;
        }
        run.tell("第 " + round.round() + " 轮" + what + "发现 " + blocking.size() + " 个要改的问题，交回开发模型修复，修完重新验证和审查");
        fix(run, ws, blocking, what, null);
    }

    /** The developer fixes {@code issues} in its own conversation; then everything from verify on runs again. */
    private void fix(HarnessRun run, Workspace ws, List<HarnessState.Finding> issues, String from, String feedback) {
        CodingState s = st(run);
        String before = handedIn(run, CodingSubmitMcpTools.DELIVERY_NOTE);
        HarnessHost.Turn fix = turn(run, CodingPrompts.fixReview(issues, from, feedback), DEVELOP);
        if (fix.cancelled()) {
            run.stopped(s.current());
            return;
        }
        ws.commitAll(s, "按" + from + "意见修改（第 " + s.loopRound + " 轮）");
        ws.recordChanges(s);
        checkpoint(run, ws, s);
        s.handoff = (s.handoff == null ? "" : s.handoff + "\n\n") + "（第 " + s.loopRound + " 轮修改后）\n"
                + handedIn(run, CodingSubmitMcpTools.DELIVERY_NOTE, before, fix.text());
        s.pendingRebuttals = CodingPrompts.parseRebuttals(fix.text());
        s.fixBudget = FIX_ROUNDS;
        resetFrom(s, VERIFY); // the fix is verified and reviewed again
        // The developer's own conversation just made the change; the fix conversation's picture of the code is stale.
        s.fixConversation = null;
        s.fixConversationStarted = false;
        run.save();
    }

    /** The user answered a stop: deliver as it is, or send their words (or just another go) back to the developer. */
    private void afterStop(HarnessRun run, HarnessState.Step step, Workspace ws, String answer) {
        CodingState s = st(run);
        if (CodingPrompts.approves(answer) && !answer.contains("继续")) {
            run.note("你确认可以交付，剩下的问题不再修");
            s.stopReason = null;
            for (String key : List.of(REVIEW, ACCEPT)) {
                s.steps.stream().filter(st -> st.key.equals(key) && st.status != Status.DONE)
                        .forEach(st -> run.done(st, "你确认交付"));
            }
            return;
        }
        run.begin(step);
        s.stopReason = null;
        s.loopBase = s.reviews.size(); // the stop rules count afresh
        s.spendBase = run.host().spend(run.task()).doubleValue();
        List<HarnessState.Finding> left = lastSentBack(s);
        if (left.isEmpty()) {
            left = s.findings.stream().filter(HarnessState.Finding::blocking).toList(); // a task from before the loop
        }
        fix(run, ws, left, "审查", CodingPrompts.approves(answer) ? null : answer);
    }

    /** What went back to the developer last: the bug-level issues of the last round that didn't pass. */
    private static List<HarnessState.Finding> lastSentBack(CodingState s) {
        for (int i = s.reviews.size() - 1; i >= 0; i--) {
            HarnessState.ReviewRound r = s.reviews.get(i);
            if (!r.passed()) {
                return r.findings().stream().filter(HarnessState.Finding::blocking).toList();
            }
            if (r.kind().equals(REVIEW)) {
                break; // a passed review: whatever was before it is settled
            }
        }
        return List.of();
    }

    /** The reviewer's rulings on the developer's objections; an accepted one drops that issue from now on. */
    private static List<HarnessState.Rebuttal> rule(CodingState s, List<CodingPrompts.Ruling> rulings) {
        List<HarnessState.Rebuttal> out = new ArrayList<>();
        for (HarnessState.Rebuttal r : s.pendingRebuttals) {
            CodingPrompts.Ruling ruling = rulings.stream().filter(x -> x.id().equals(r.id())).findFirst().orElse(null);
            if (ruling != null && ruling.accepted() && !s.waived.contains(r.id())) {
                s.waived = new ArrayList<>(s.waived);
                s.waived.add(r.id());
            }
            out.add(new HarnessState.Rebuttal(r.id(), r.reason(), ruling == null ? null : ruling.accepted() ? "accepted" : "rejected",
                    ruling == null ? null : ruling.reason()));
        }
        s.pendingRebuttals = new ArrayList<>();
        return out;
    }

    private HarnessState.ReviewRound record(CodingState s, String kind, Looked look, String verdict, boolean passed,
                                            List<HarnessState.Finding> findings, List<HarnessState.Criterion> criteria,
                                            List<HarnessState.Rebuttal> rebuttals) {
        HarnessState.ReviewRound round = new HarnessState.ReviewRound(s.loopRound, kind, Instant.now(), look.model(), verdict,
                passed, (int) findings.stream().filter(HarnessState.Finding::blocking).count(), List.copyOf(findings),
                List.copyOf(criteria), rebuttals, look.reverted());
        s.reviews = new ArrayList<>(s.reviews);
        s.reviews.add(round);
        return round;
    }

    /** {@code reverted}: the reviewer changed files, and they were put back. */
    private record Looked(HarnessHost.Turn turn, boolean reverted, String model) {
    }

    /**
     * One look at the work by the reviewing model, in a conversation of its own, read-only: whatever it changes in the
     * worktree is undone. If that model can't run, the developer's model looks instead (still in a new conversation).
     * {@code maxTools}: the platform ends the turn after this many tool calls (0: no budget).
     */
    private Looked look(HarnessRun run, Workspace ws, String prompt, String label, int maxTools) {
        return look(run, ws, prompt, label, maxTools, false);
    }

    private Looked look(HarnessRun run, Workspace ws, String prompt, String label, int maxTools, boolean smallChange) {
        CodingState s = st(run);
        // A conflict review only judges the conflict hunks. Likewise, a tiny diff is self-contained enough for the
        // cheapest independent checker; full changes retain the stronger, cross-vendor reviewer.
        HarnessHost.Model model = (RESOLVE_REVIEW.equals(label) || smallChange)
                ? checker(run, smallChange).orElseGet(() -> reviewer(run)) : reviewer(run);
        Workspace.Snapshot before = ws.snapshot(s);
        HarnessHost.Turn turn;
        try {
            turn = run.reviewTurn(model, prompt, UUID.randomUUID().toString(), label, maxTools);
        } catch (RuntimeException e) {
            if (model == null || run.cancelled()) {
                throw e;
            }
            log.warn("task {}: reviewer {} failed, the developer's model looks instead", run.task().id(), model.model(), e);
            run.note("审查模型 " + model.model() + " 出错（" + firstLine(e.getMessage()) + "），这一轮改用开发模型、开新会话");
            ws.restore(s, before);
            model = null;
            turn = run.reviewTurn(null, prompt, UUID.randomUUID().toString(), label, maxTools);
        }
        boolean reverted = ws.restore(s, before);
        if (reverted) {
            run.note("审查模型改动了工作区里的文件，已撤销（审查只读）");
        }
        run.save();
        return new Looked(turn, reverted, model == null ? run.task().model() : model.model());
    }

    /** Who looks at the work this round; a new pick goes into the task's 「模型选择」. Null: the developer's own model. */
    private static HarnessHost.Model reviewer(HarnessRun run) {
        CodingState s = st(run);
        TaskModelChoice choice = run.host().reviewer(run.task()).filter(c -> c.model() != null).orElse(null);
        if (choice == null) {
            return null;
        }
        if (!choice.model().equals(s.reviewerModel)) {
            run.host().recordChoice(choice);
            s.reviewerModel = choice.model();
            s.reviewerCli = choice.cli();
            run.note("审查用 " + choice.model() + "：" + choice.reasoning());
        }
        return new HarnessHost.Model(choice.model(), choice.cli());
    }

    /** The cheap independent checker for a bounded review; the host records its model choice. */
    private static java.util.Optional<HarnessHost.Model> checker(HarnessRun run, boolean smallChange) {
        try {
            java.util.Optional<HarnessHost.Model> model = run.host().checkerModel(run.task());
            if (smallChange) model.ifPresent(m -> {
                CodingState s = st(run);
                if (!m.model().equals(s.reviewerModel)) {
                    s.reviewerModel = m.model();
                    s.reviewerCli = m.cli();
                    run.note("小改动审查用便宜模型：" + m.model());
                }
            });
            return model;
        } catch (RuntimeException e) {
            return java.util.Optional.empty();
        }
    }

    /** Why the loop stopped, what is left, and how the count went round by round. */
    static String stopMessage(CodingState s, String reason, List<HarnessState.Finding> left) {
        StringBuilder sb = new StringBuilder("审查停下来了：").append(reason).append("。\n\n**还没解决的问题**\n");
        left.forEach(f -> sb.append("- [").append(CodingPrompts.label(f.severity())).append("] ").append(ReviewLoop.tag(f.id()))
                .append(" ").append(f.text()).append(f.where() == null ? "" : "（" + f.where() + "）").append("\n"));
        sb.append("\n**每轮的变化**\n");
        for (HarnessState.ReviewRound r : s.reviews) {
            sb.append("- 第 ").append(r.round()).append(" 轮").append(r.kind().equals(ACCEPT) ? "验收" : "审查")
                    .append("（").append(r.model() == null ? "?" : r.model()).append("）：")
                    .append(r.passed() ? "通过" : r.blocking() + " 个要改的问题").append("\n");
        }
        return sb.append("\n可以回复修改意见让它接着改（回复「继续」按现在的问题再修一轮）。\n\n👉 下一步：回复「确认交付」照现在的样子交付").toString();
    }

    /**
     * Merges or pushes. A reply to a stop here is acted on: "继续" tries again (the user cleared what was in the way);
     * anything else is their word on the conflicts, for the resolver.
     */
    private void deliver(HarnessRun run, HarnessState.Step step, Workspace ws, String answer) throws IOException {
        CodingState s = st(run);
        if (answer != null) {
            // A terse, unambiguous confirmation doesn't need a model turn; anything else goes to the developer,
            // which answers in its own words and names the action. The platform still performs the merge.
            String spoken;
            String action;
            String quick = CodingPrompts.quickDelivery(answer);
            if (quick != null) {
                spoken = "";
                action = quick;
                run.note("按你的明确指令交付：" + firstLine(answer));
            } else {
                HarnessHost.Turn said = run.workOn(null,
                        CodingPrompts.deliveryChat(s.baseBranch, s.branch, ws.localBranches(s), step.note, answer),
                        s.conversation, !s.conversationStarted, DELIVERY_CHAT);
                s.conversationStarted = true;
                spoken = CodingPrompts.withoutAction(said.text());
                action = said.cancelled() ? null : CodingPrompts.actionOf(said.text());
            }
            if (action == null || action.equals("HOLD")) {
                run.waitFor(step, spoken.isBlank() ? "没有合并：没有看出你要交付。" : spoken);
                return;
            }
            String target = action.length() > "MERGE".length() ? action.substring("MERGE".length()).strip() : "";
            if (target.isBlank()) {
                target = s.baseBranch;
            }
            if (target.equals(s.branch) || !ws.hasBranch(s, target)) {
                run.waitFor(step, "本地没有可合并进的 " + target + "。可用分支：" + ws.localBranches(s)
                        + (spoken.isBlank() ? "" : "\n\n" + spoken));
                return;
            }
            s.deliveryTarget = target;
            if (!spoken.isBlank()) {
                run.tell(spoken); // what the developer says to the user
            }
            if (!CodingPrompts.bareApproval(answer)) {
                s.conflictHint = answer; // their word on the conflicts
            }
            s.resolveTimes = 0; // the user said go on: the count starts over
        }
        if (answer == null && s.delivery.equals("merge") && s.mode.equals("local")) {
            boolean clear = !s.criteria.isEmpty() && s.criteria.stream().allMatch(HarnessState.Criterion::met)
                    && !s.reviews.isEmpty() && s.reviews.get(s.reviews.size() - 1).passed();
            var d = run.host().proxyDecide(run.task(), com.superagent.core.proxyconfirm.ConfirmType.MERGE_LOCAL,
                    Map.of("clear", clear, "why", "验证和审查都已通过，合并回 " + s.deliveryBranch()));
            if (!d.confirmed() && d.reason() != null) { // asked to confirm merges and unsure: the person decides
                run.waitFor(step, "SuperAgent 没有代你确认合并：" + d.reason() + "\n\n👉 下一步：回复「继续」合并");
                return;
            }
        }
        run.begin(step);
        String message = commitMessage(run.task(), s);
        if (s.delivery.equals("merge") && s.mode.equals("local")) {
            Workspace.Merge m = ws.mergeLocal(s, message, () -> check(run, s, ws).passed(), sha -> {
                s.deliveryResult = sha;
                run.save();
            });
            if (!m.conflicts().isEmpty()) {
                if (s.resolveTimes >= RESOLVE_TIMES) {
                    run.waitFor(step, s.deliveryBranch() + " 一直有新提交：冲突已经解决了 " + s.resolveTimes + " 次，每次合并前又和新的提交冲突（"
                            + String.join("、", m.conflicts()) + "）。等 " + s.deliveryBranch() + " 稳定一些再合并。"
                            + "\n\n👉 下一步：回复「继续」再解决一次");
                    return;
                }
                s.resolveTimes++;
                toResolve(run, step, m.conflicts());
                return;
            }
            if (m.problem() != null) {
                run.waitFor(step, m.problem());
                return;
            }
            long resolved = s.conflicts.stream().filter(CodingState.ConflictRound::passed).count();
            s.deliveryResult = m.commit();
            s.deliveryNote = "已合并进 " + s.deliveryBranch() + "（提交 " + CodingPrompts.shortSha(m.commit()) + "）"
                    + (m.rebased() ? "，合并前变基到了最新提交并重新验证" : "")
                    + (resolved > 0 && s.conflictHint != null ? "，合并前按你的指示解决了冲突"
                    : resolved > 0 ? "，合并前自动解决了冲突并重新验证、审查" : "");
            s.conflictHint = null;
            s.resolveTimes = 0;
            run.workIn(s.repoRoot);
        } else {
            Map<String, String> auth = remoteAuth(run.host(), run.task().createdBy(), s);
            ws.commitAll(s, message);
            String problem = ws.push(s, auth);
            if (problem != null) {
                throw new IllegalArgumentException(problem + "。确认你有这个仓库的推送权限后回复「继续」");
            }
            Auth a = remoteToken(run.host(), run.task().createdBy(), s);
            if (a.token() == null) {
                s.deliveryNote = "分支 " + s.branch + " 已推送；这个平台还不能自动开 PR，请在网页上从这个分支创建";
            } else {
                String url = pullRequests.open(a.connector(), s.repo, a.token(), s.branch, s.deliveryBranch(), run.task().title(),
                        prBody(run.task(), s));
                s.deliveryResult = url;
                s.deliveryNote = "已推送分支 " + s.branch + " 并开了 " + (a.connector().equals(PullRequests.GITHUB) ? "PR" : "MR");
            }
        }
        run.done(step, s.deliveryNote);
        run.note("✅ " + s.deliveryNote);
        run.finish(output(run.task(), s));
    }

    /** Whether a reply lets the task go on as it proposed, wherever it stopped. */
    public static boolean approving(String reply) {
        return CodingPrompts.approves(reply) || CodingPrompts.goesOn(reply);
    }

    /** Whether it says to hold on, or asks something. */
    public static boolean holding(String reply) {
        return CodingPrompts.holds(reply);
    }

    /**
     * Whether what someone adds to the user's words may go along at this stop: only where words are changes to make,
     * never where they choose the repository or let a merge go on.
     */
    public static boolean takesNote(String waitingOn) {
        return List.of(SPEC, DEVELOP, VERIFY, REVIEW, ACCEPT).contains(waitingOn);
    }

    @Override
    public boolean approvesReply(String reply) {
        return approving(reply);
    }

    @Override
    public boolean takesUserNote(String waitingOn) {
        return takesNote(waitingOn);
    }

    @Override
    public boolean holdsRequirement(String reply) {
        return holding(reply);
    }

    @Override
    public String targets(String owner, String agentId) {
        CodingTargetsMcpTools tool = targets == null ? null : targets.getIfAvailable();
        return tool == null ? null : tool.targets(owner, agentId);
    }

    @Override
    public boolean codes() {
        return true;
    }

    /** A reply that isn't a go-ahead touches nothing: what it would have done can't be taken back. */
    private static void notGoingOn(HarnessRun run, HarnessState.Step step, String answer) {
        String base = st(run).deliveryBranch();
        run.waitFor(step, "没有合并，也没有改动 " + base + "：你的回复（「" + firstLine(answer) + "」）没有说要继续。"
                + "\n\n👉 下一步：回复「继续」，或说明怎么处理（比如：继续，以 " + base + " 为准）");
    }

    // --- resolving conflicts ---

    /** The rebase before merging conflicted: a 「解决冲突」 step goes in before delivery (again, if there was one). */
    private void toResolve(HarnessRun run, HarnessState.Step deliver, List<String> files) {
        CodingState s = st(run);
        HarnessState.Step r = s.steps.stream().filter(st -> st.key.equals(RESOLVE)).findFirst().orElse(null);
        if (r == null) {
            r = new HarnessState.Step(RESOLVE, "解决冲突");
            s.steps.add(s.indexOf(deliver), r);
        }
        r.status = Status.PENDING;
        r.startedAt = null;
        r.finishedAt = null;
        r.note = null;
        deliver.status = Status.PENDING;
        deliver.startedAt = null;
        deliver.note = null;
        run.tell("合并到 " + s.deliveryBranch() + " 时和它上面的新提交有冲突（" + String.join("、", files) + "），正在自动解决，解决后重新验证和审查");
        run.save();
    }

    /** What a developer's go at the conflicts left: its summary, and the commit it was on (null: a fix after the rebase). */
    private record Attempt(String summary, String commit) {
    }

    /**
     * Rebases onto the base branch and has the developer resolve each conflicted commit, in its own conversation; then
     * checks the result. A go that doesn't pass goes back with the reason, {@link #RESOLVE_ROUNDS} at most per commit;
     * then, or when the two sides contradict each other, the rebase is undone and the user decides.
     */
    private void resolve(HarnessRun run, HarnessState.Step step, Workspace ws, String answer) {
        CodingState s = st(run);
        if (answer != null && CodingPrompts.holds(answer)) {
            notGoingOn(run, step, answer); // "先别合并" / a question: nothing is resolved on it
            return;
        }
        if (answer != null && !CodingPrompts.bareApproval(answer)) {
            s.conflictHint = answer;
        }
        String title = run.task().title();
        run.begin(step, "解决冲突 · 第 " + (s.conflicts.size() + 1) + " 轮");
        Workspace.Conflict c = ws.startRebase(s);
        run.save();
        if (c != null && c.files().isEmpty()) {
            // The resolution is already in the tree (a retry after the platform's own step failed): only go on with it.
            Workspace.Continued k = ws.continueRebase(s);
            run.save();
            c = k.next() != null ? k.next() : k.done() ? null : c;
        }
        if (c != null && !ws.writable(s.dir)) {
            run.waitFor(step, "工作区现在不能写（运行环境拒绝了写入），这一轮没有开始解决冲突。恢复写权限后回复「继续」。");
            return;
        }
        List<String> files = new ArrayList<>(c != null ? c.files() : lastFiles(s));
        StringBuilder snippets = new StringBuilder();
        String feedback = null;
        int round = 0;
        boolean fixing = false;
        boolean headed = true; // begin() headed the first round
        while (true) {
            List<HarnessState.PlatformCheck> checks = new ArrayList<>();
            Attempt attempt = new Attempt(null, null);
            if (c != null || fixing) {
                if (round == RESOLVE_ROUNDS) {
                    giveUp(run, step, ws, files, feedback);
                    return;
                }
                round++;
                if (!headed) {
                    heading(run, s);
                }
                headed = false;
                // A later go at the same commit already has the spec and the conflicted parts in the conversation:
                // a short prompt keeps the retry cheap.
                boolean again = c != null && c.commit().equals(s.resolveCommit);
                String prompt = c != null
                        ? (again ? CodingPrompts.resolveAgain(s, c, feedback, round)
                                 : CodingPrompts.resolve(title, s, c, feedback, round))
                        : CodingPrompts.resolveFix(s, feedback, round);
                if (c != null) {
                    s.resolveCommit = c.commit();
                }
                HarnessHost.Turn turn = turn(run, prompt, RESOLVE);
                if (turn.cancelled()) {
                    run.stopped(step); // a rebase under way is picked up where it stopped
                    return;
                }
                attempt = new Attempt(firstLine(turn.text()), c == null ? null : c.commit());
                if (CodingPrompts.intentClash(turn.text())) {
                    ws.rollbackRebase(s);
                    String why = "两边的改动意图互相矛盾，需要你决定";
                    recordConflict(run, attempt, files, checks, null, false, why);
                    run.waitFor(step, clashMessage(s, turn.text()));
                    return;
                }
                if (c != null) {
                    c.hunks().forEach((f, h) -> snippets.append("\n### ").append(f).append("\n```\n").append(h).append("```\n"));
                    List<String> left = ws.markers(s, c.files());
                    checks.add(new HarnessState.PlatformCheck("冲突标记", left.isEmpty(),
                            left.isEmpty() ? "没有遗留" : "还有冲突标记：" + String.join("、", left)));
                    if (!left.isEmpty()) {
                        feedback = "这些文件里还有冲突标记（<<<<<<< / ======= / >>>>>>>）：" + String.join("、", left);
                        recordConflict(run, attempt, files, checks, null, false, feedback);
                        continue;
                    }
                    Workspace.Continued k = ws.continueRebase(s);
                    run.save();
                    if (!k.done() && k.next() == null) {
                        // git itself refused (not the content): try the platform's step once more before asking the model
                        k = ws.continueRebase(s);
                        run.save();
                    }
                    if (k.next() != null) { // this commit went in; the next one conflicts too
                        checks.add(new HarnessState.PlatformCheck("继续变基", true, "提交 " + c.commit() + " 已应用；下一个提交 "
                                + k.next().commit() + " 也有冲突"));
                        recordConflict(run, attempt, files, checks, null, true, null);
                        c = k.next();
                        k.next().files().stream().filter(f -> !files.contains(f)).forEach(files::add);
                        round = 0;
                        feedback = null;
                        continue;
                    }
                    if (!k.done()) {
                        checks.add(new HarnessState.PlatformCheck("继续变基", false, k.error()));
                        feedback = "git rebase --continue 没有成功：" + k.error();
                        recordConflict(run, attempt, files, checks, null, false, feedback);
                        c = ws.startRebase(s);
                        continue;
                    }
                    checks.add(new HarnessState.PlatformCheck("继续变基", true, "变基完成，接到了 " + s.deliveryBranch()
                            + " @ " + CodingPrompts.shortSha(s.baseSha)));
                    c = null;
                } else {
                    ws.commitAll(s, "解决冲突后修正（第 " + round + " 轮）");
                }
            }
            headed = false;
            ws.recordChanges(s);
            CodingState.Round v = check(run, s, ws);
            checks.add(new HarnessState.PlatformCheck("验证命令", v.passed(),
                    v.passed() ? "第 " + v.round() + " 轮全部通过" : "没通过：" + failing(v)));
            String verdict = null;
            String reason = null;
            if (v.passed() && files.isEmpty()) {
                // nothing was resolved (the rebase went cleanly): the checks are all there is to judge
            } else if (!v.passed()) {
                StringBuilder why = new StringBuilder("验证命令没有通过：");
                v.checks().stream().filter(x -> x.exitCode() != 0).forEach(x -> why.append("\n命令：").append(x.command())
                        .append(" → 退出码 ").append(x.exitCode()).append("\n输出末尾：\n").append(Git.tail(x.logTail(), CodingPrompts.LOG_CHARS)));
                reason = why.toString();
            } else {
                String reviewed = ws.tree(s);
                if (reviewed != null && reviewed.equals(s.reviewedTree) && "PASS".equals(s.reviewedVerdict)) {
                    // The same content passed review a moment ago: no need for the reviewer to look again.
                    verdict = "PASS";
                    checks.add(new HarnessState.PlatformCheck("审查", true, "和上次通过的改动相同，沿用上次的审查结果"));
                } else {
                    String prompt = CodingPrompts.resolveReview(title, s, files, snippets.toString(),
                            ws.diff(s, files, 60_000));
                    Looked look = look(run, ws, prompt, RESOLVE_REVIEW, RESOLVE_REVIEW_TOOLS);
                    if (look.turn().cancelled()) {
                        run.stopped(step);
                        return;
                    }
                    if (look.turn().hitBudget()) {
                        run.note("解决冲突的审查用到了工具调用上限（" + RESOLVE_REVIEW_TOOLS + " 次），先停下来要结论");
                    }
                    CodingPrompts.Review r = CodingPrompts.parseReview(look.turn().text());
                    if (blankReview(look)) {
                        boolean cut = look.turn().hitBudget();
                        run.note(cut ? "解决冲突的审查用完了工具调用预算还没给结论，换新会话、只读冲突改动重问一次"
                                : "解决冲突的审查没有给出结论，换新会话重问一次");
                        look = look(run, ws, prompt + (cut ? CodingPrompts.concludeNote(null) : CodingPrompts.retryNote()),
                                RESOLVE_REVIEW, CONCLUDE_TOOLS);
                        if (look.turn().cancelled()) {
                            run.stopped(step);
                            return;
                        }
                        if (blankReview(look)) {
                            // Two looks without a verdict is not a wrong resolution: nobody has judged it. A person decides.
                            run.waitFor(step, "解决冲突的审查两次都没有给出结论（没写 VERDICT，也没列问题），平台没法判断冲突合得对不对。"
                                    + "\n\n👉 下一步：回复「继续」让审查再看一次，或者直接说明冲突该怎么合",
                                    com.superagent.core.advancement.WaitKind.BLOCKED, null);
                            return;
                        }
                        r = CodingPrompts.parseReview(look.turn().text());
                    }
                    List<HarnessState.Finding> blocking = r.findings().stream().filter(HarnessState.Finding::blocking).toList();
                    verdict = r.verdict();
                    boolean ok = blocking.isEmpty() && "PASS".equals(verdict);
                    checks.add(new HarnessState.PlatformCheck("审查", ok, look.model() + " · VERDICT: " + verdict
                            + (blocking.isEmpty() ? "" : " · " + blocking.size() + " 个问题")));
                    if (ok) {
                        s.reviewedTree = reviewed;
                        s.reviewedVerdict = "PASS";
                    }
                    if (!ok) {
                        StringBuilder why = new StringBuilder("审查（").append(look.model()).append("）认为解决得不对：");
                        blocking.forEach(f -> why.append("\n- [").append(CodingPrompts.label(f.severity())).append("] ")
                                .append(f.text()).append(f.where() == null ? "" : "（" + f.where() + "）"));
                        if (blocking.isEmpty()) {
                            why.append("没有给出 `VERDICT: PASS`");
                        }
                        reason = why.toString();
                    }
                }
            }
            recordConflict(run, attempt, files, checks, verdict, reason == null, reason);
            if (reason == null) {
                ws.keepRebase(s);
                run.done(step, "解决了 " + files.size() + " 个文件的冲突：" + String.join("、", files));
                return;
            }
            feedback = reason;
            fixing = true;
        }
    }

    /** An answer with neither a verdict nor a single finding: it cannot be judged, so it is asked again. */
    private static boolean blankReview(Looked look) {
        String text = look.turn().text();
        return !CodingPrompts.hasVerdict(text) && CodingPrompts.parseReview(text).findings().isEmpty();
    }

    /** A later round's heading in the run log ("── 解决冲突 · 第 2 轮 ──"). */
    private static void heading(HarnessRun run, CodingState s) {
        run.note("── 解决冲突 · 第 " + (s.conflicts.size() + 1) + " 轮 ──");
    }

    private void recordConflict(HarnessRun run, Attempt a, List<String> files, List<HarnessState.PlatformCheck> checks,
                                String verdict, boolean passed, String reason) {
        CodingState s = st(run);
        s.conflicts = new ArrayList<>(s.conflicts);
        s.conflicts.add(new CodingState.ConflictRound(s.conflicts.size() + 1, Instant.now(),
                a.summary() == null ? null : run.task().model(), a.commit(), List.copyOf(files), a.summary(),
                List.copyOf(checks), verdict, passed, reason));
        run.note((passed ? "✓ " : "✕ ") + "解决冲突第 " + s.conflicts.size() + " 轮" + (passed ? "通过" : "没通过：" + firstLine(reason)));
        run.save();
    }

    private static List<String> lastFiles(CodingState s) {
        return s.conflicts.isEmpty() ? List.of() : s.conflicts.get(s.conflicts.size() - 1).files();
    }

    /**
     * Out of rounds: the branch goes back to how it was before the rebase (a rebase under way aborted, one that went
     * through and the fixes after it undone) and the user decides.
     */
    private static void giveUp(HarnessRun run, HarnessState.Step step, Workspace ws, List<String> files, String reason) {
        CodingState s = st(run);
        ws.rollbackRebase(s);
        run.save();
        run.waitFor(step, "解决和 " + s.deliveryBranch() + " 的冲突试了 " + RESOLVE_ROUNDS + " 轮还没通过，没有合并。\n\n**冲突的文件**："
                + String.join("、", files) + "\n\n**最后一轮没通过的原因**\n" + Git.tail(reason, 1500)
                + "\n\n可以回复怎么解（比如「以 " + s.deliveryBranch() + " 为准」「保留双方，……」），它会照这个再试；也可以停止任务。"
                + "\n\n👉 下一步：回复「继续」再试 " + RESOLVE_ROUNDS + " 轮");
    }

    private static String clashMessage(CodingState s, String text) {
        String said = text.lines().filter(l -> !CodingPrompts.intentClash(l)).collect(java.util.stream.Collectors.joining("\n")).strip();
        return "合并到 " + s.deliveryBranch() + " 时有冲突，而且两边的改动意图互相矛盾，开发模型没有硬合，等你决定：\n\n"
                + Git.tail(said, 3000) + "\n\n👉 下一步：回复你的决定（比如「以 " + s.deliveryBranch() + " 为准」「保留双方」），会照它重新解决";
    }

    // --- checks ---

    /** Runs every verify command in the workspace; passing means every one exited 0. */
    private CodingState.Round check(HarnessRun run, CodingState s, Workspace ws) {
        String tree = ws.tree(s);
        if (tree != null && tree.equals(s.verifiedTree) && s.verifiedRound != null) {
            run.note("工作区和上次通过验证时完全相同（树 " + tree.substring(0, Math.min(8, tree.length()))
                    + "），直接复用上次的结果，不再重跑验证命令");
            return s.verifiedRound;
        }
        Git git = new Git(env());
        java.util.Set<String> untrackedBefore = ws.untracked(s);
        List<CodingState.Check> checks = new ArrayList<>();
        // Last round's failures first: they are what a fix round changed, and the rest only has to be proven again once.
        List<String> order = failingFirst(s);
        boolean stopped = false;
        for (int i = 0; i < order.size(); i++) {
            String cmd = order.get(i);
            run.note("▶ " + cmd);
            Git.Result r = git.shell(Path.of(s.dir), cmd, checkTimeoutSeconds);
            checks.add(new CodingState.Check(cmd, r.exit(), r.millis(), Git.tail(r.output(), CodingPrompts.LOG_CHARS)));
            run.note((r.ok() ? "✓ " : "✕ ") + cmd + " · 退出码 " + r.exit() + " · " + seconds(r.millis())
                    + (CodingPrompts.commandNotRun(r.exit()) ? " · 命令没跑起来" : ""));
            if (run.cancelled()) {
                break;
            }
            if (!r.ok()) {
                // One failure is enough to send the round back: the rest would only spend time and tokens on code that
                // is about to change.
                stopped = i < order.size() - 1;
                if (stopped) {
                    run.note("还有 " + (order.size() - i - 1) + " 条没跑（上一条失败就先停了，修完再跑）");
                }
                break;
            }
        }
        ws.noteGenerated(s, untrackedBefore); // their build output and caches: never part of a commit
        boolean passed = !stopped && !checks.isEmpty() && checks.size() == order.size()
                && checks.stream().allMatch(c -> c.exitCode() == 0);
        CodingState.Round round = new CodingState.Round(s.rounds.size() + 1, Instant.now(), passed, checks, null);
        s.rounds = new ArrayList<>(s.rounds);
        s.rounds.add(round);
        if (passed) {
            s.verifiedTree = tree;
            s.verifiedRound = round;
        }
        run.save();
        return round;
    }

    // --- helpers ---
    /** The requirement this task is for, if the platform can read it; null otherwise (older hosts, tests). */
    /** The cheaper model that writes the spec, where the platform offers one; null: the task's own. */
    private static HarnessHost.Model plannerModel(HarnessRun run) {
        try {
            return run.host().plannerModel(run.task());
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** A spec turn: on the planner model in a conversation of its own, else on the task's own (as before). */
    /**
     * A remote repository's branch goes to the remote after each piece of work (no PR): the code then outlives the
     * machine it was written on (v0.4 §8). A push that fails is said and the work goes on; delivering pushes again.
     */
    private void checkpoint(HarnessRun run, Workspace ws, CodingState s) {
        if (!"remote".equals(s.mode)) {
            return;
        }
        String problem = ws.push(s, remoteAuth(run.host(), run.task().createdBy(), s));
        if (problem != null) {
            run.note("这一块的改动没推到远程（交付时会再推）：" + problem);
        }
    }

    /**
     * The machine its clone was on can't take runs any more (gone, revoked, draining): a remote repository's task
     * carries on on another, from its branch as last pushed, in a new conversation (that machine had the old one).
     * A local repository's stays: its code is only there.
     */
    private void carryOnElsewhereIfGone(HarnessRun run, Workspace ws, CodingState s) throws IOException {
        if (!"remote".equals(s.mode) || s.dir == null || run.host().machineUp(s.dir)) {
            return;
        }
        String was = s.machineName != null ? s.machineName : s.machine;
        s.workRoot = null;
        place(run.host(), run.task(), s);
        Path dir = ws.provision(s, Path.of(s.workRoot), run.task().id(), remoteAuth(run.host(), run.task().createdBy(), s));
        run.workIn(dir.toString());
        s.conversation = UUID.randomUUID().toString();
        s.conversationStarted = false;
        s.fixConversation = null;
        run.note("原来的执行机器" + (was == null ? "" : "（" + was + "）") + "不在了：换到 "
                + (s.machineName != null ? s.machineName : s.machine) + "，"
                + (s.pushed ? "从远程分支 " + s.branch + " 接着做（最后一次推送之后的改动没有了）"
                        : "分支还没推到远程，从头重新开发"));
        run.save();
    }

    /** What the agent has handed in under {@code note} so far (null: nothing). */
    private static String handedIn(HarnessRun run, String note) {
        return run.host().notes(run.task()).get(note);
    }

    /**
     * What the agent handed in under {@code note} during the turn that just ended (it differs from {@code before}),
     * else {@code reply}: a model that didn't call the tool wrote it in its reply, as before the tools existed.
     */
    private static String handedIn(HarnessRun run, String note, String before, String reply) {
        String now = handedIn(run, note);
        return now != null && !now.isBlank() && !now.equals(before) ? now : reply;
    }

    @Override
    public List<String> taskTools() {
        return CodingSubmitMcpTools.TOOLS;
    }

    private HarnessHost.Turn specTurn(HarnessRun run, HarnessHost.Model plan, String prompt) {
        return plan == null ? turn(run, prompt, SPEC) : run.turnOn(plan, prompt, UUID.randomUUID().toString(), SPEC);
    }

    private static String requirement(HarnessRun run) {
        try {
            return run.host().requirement(run.task());
        } catch (RuntimeException e) {
            return null;
        }
    }

    private HarnessHost.Turn turn(HarnessRun run, String prompt, String label) {
        CodingState s = st(run);
        boolean first = !s.conversationStarted;
        // A develop turn (and its fix/plan retries) gets a tool budget: the platform stops it and asks for the
        // code, instead of letting an exploration run for an hour.
        HarnessHost.Turn t = DEVELOP.equals(label)
                ? run.workOn(null, prompt, s.conversation, first, label, DEVELOP_TOOLS)
                : run.turn(prompt, s.conversation, first, label);
        s.conversationStarted = true;
        run.save();
        return t;
    }

    /** The owner's token for this remote, if one may be sent there (see {@link PullRequests#connectorFor}). */
    private record Auth(String connector, String token) {
    }

    private static Auth remoteToken(HarnessHost host, String owner, CodingState s) {
        String gitlab = host.connectorSite(PullRequests.GITLAB, owner).orElse(null);
        String connector = PullRequests.connectorFor(s.repo, gitlab);
        String token = connector == null ? null : host.connectorToken(connector, owner).orElse(null);
        return new Auth(connector, token);
    }

    /**
     * The credentials for a remote: only an https repository on a code host the owner authorized (github.com, or the
     * GitLab site their token was verified on), with their own token. Never the server's own keys (ssh), never an
     * arbitrary host, and git may use no other protocol (a redirect or submodule can't switch to file:// or ssh).
     */
    private static Map<String, String> remoteAuth(HarnessHost host, String owner, CodingState s) {
        if (!s.mode.equals("remote")) {
            return Map.of(); // a local repository under the admin's directories
        }
        String lower = s.repo.toLowerCase(java.util.Locale.ROOT);
        if (lower.startsWith("http://")) {
            throw new IllegalArgumentException("仓库地址用的是 http，令牌会明文传输：请改用 https 地址");
        }
        if (!lower.startsWith("https://")) {
            throw new IllegalArgumentException("远程仓库只支持 https 地址（不用服务器自己的 ssh 密钥）：请改成 https://… 的地址");
        }
        Auth a = remoteToken(host, owner, s);
        if (a.connector() == null) {
            throw new IllegalArgumentException("只能用 GitHub，或你在「连接」页授权过的 GitLab 上的仓库；" + Workspace.host(s.repo)
                    + " 不在其中。是公司的 GitLab 的话，请在「连接」页的 GitLab 里填它的地址（" + PullRequests.siteOf(s.repo) + "）和你的个人访问令牌");
        }
        if (a.token() == null) {
            throw new IllegalArgumentException(a.connector().equals(PullRequests.GITHUB)
                    ? "用 GitHub 仓库需要你的授权：请到「连接」页授权 GitHub"
                    : "用这个 GitLab 的仓库需要你的授权：请到「连接」页的 GitLab 里填地址和个人访问令牌");
        }
        Map<String, String> env = new java.util.HashMap<>(Workspace.auth(PullRequests.siteOf(s.repo), a.connector(), a.token()));
        env.put("GIT_ALLOW_PROTOCOL", "https");
        return env;
    }

    /** The spec as the user approves it in the chat: goal, criteria, commands, then the answer that approves it. */
    static String specSummary(CodingState s) {
        StringBuilder sb = new StringBuilder("规格写好了，请确认。\n\n");
        String goal = CodingPrompts.section(s.spec, "目标").strip();
        if (!goal.isEmpty()) {
            sb.append("**目标**：").append(goal.length() > 300 ? goal.substring(0, 300) + "…" : goal).append("\n\n");
        }
        sb.append("**验收标准**\n");
        for (int i = 0; i < s.criteria.size(); i++) {
            sb.append(i + 1).append(". ").append(s.criteria.get(i).text()).append("\n");
        }
        sb.append("\n**验证命令**（平台自己跑，以退出码为准）\n");
        s.verifyCommands.forEach(c -> sb.append("- `").append(c).append("`\n"));
        return sb.append("\n完整规格在任务的「规格」里。要改就直接说改哪里。\n\n👉 下一步：回复「确认规格」开始开发").toString();
    }

    /** Every step from {@code key} on runs again (a change after it was checked must be checked again). */
    private static void resetFrom(CodingState s, String key) {
        boolean after = false;
        for (HarnessState.Step st : s.steps) {
            after |= st.key.equals(key);
            if (after) {
                st.status = Status.PENDING;
                st.startedAt = null;
                st.finishedAt = null;
                st.note = null;
            }
        }
    }

    private static void replaceLast(CodingState s, CodingState.Round r) {
        List<CodingState.Round> rounds = new ArrayList<>(s.rounds);
        rounds.set(rounds.size() - 1, r);
        s.rounds = rounds;
    }

    /** A check whose command a shell could not even start (2 = syntax, 126 = not runnable, 127 = not found), if any. */
    /**
     * The verify commands with last round's failures first and the rest in their own order; untouched when the last
     * round passed or there is none. Commands added since then keep their place at the end.
     */
    private static List<String> failingFirst(CodingState s) {
        List<String> all = s.verifyCommands;
        if (s.rounds == null || s.rounds.isEmpty()) {
            return all;
        }
        CodingState.Round last = s.rounds.get(s.rounds.size() - 1);
        if (last == null || last.passed()) {
            return all;
        }
        Map<String, Integer> rank = new HashMap<>();
        for (CodingState.Check c : last.checks()) {
            if (c.exitCode() != 0) {
                rank.putIfAbsent(c.command(), rank.size());
            }
        }
        if (rank.isEmpty()) {
            return all;
        }
        List<String> order = new ArrayList<>(all);
        order.sort(Comparator.comparingInt(c -> rank.getOrDefault(c, Integer.MAX_VALUE)));
        return order;
    }

    /**
     * The round before this one failed in exactly the same way (same commands, exit codes and last lines of output):
     * a fix round that changed nothing. Null when the failures differ or there is no round before.
     */
    private static String unchangedFailure(CodingState.Round round, java.util.List<CodingState.Round> rounds) {
        if (rounds == null || rounds.size() < 2) {
            return null;
        }
        CodingState.Round before = rounds.get(rounds.size() - 2);
        String now = signature(round);
        return !now.isEmpty() && now.equals(signature(before)) ? failing(round) : null;
    }

    private static String signature(CodingState.Round round) {
        StringBuilder sb = new StringBuilder();
        round.checks().stream().filter(c -> c.exitCode() != 0).forEach(c -> sb.append(c.command()).append(' ').append(c.exitCode())
                .append(' ').append(Git.tail(c.logTail(), 240)).append('\n'));
        return sb.toString();
    }

    private static String commandNotRun(CodingState.Round r) {
        return r.checks().stream().filter(c -> CodingPrompts.commandNotRun(c.exitCode()))
                .map(CodingState.Check::command).findFirst().orElse(null);
    }

    private static String failing(CodingState.Round r) {
        return String.join("、", r.checks().stream().filter(c -> c.exitCode() != 0).map(CodingState.Check::command).toList());
    }

    private static String commitMessage(Task task, CodingState s) {
        return CommitMessage.of(task.title(), task.id(), s.criteria.stream().map(HarnessState.Criterion::text).toList(), s.files);
    }

    private static String prBody(Task task, CodingState s) {
        StringBuilder sb = new StringBuilder("## 规格\n\n").append(s.spec == null ? "" : s.spec).append("\n\n## 验证\n\n");
        CodingState.Round last = s.rounds.isEmpty() ? null : s.rounds.get(s.rounds.size() - 1);
        if (last != null) {
            last.checks().forEach(c -> sb.append("- `").append(c.command()).append("` → 退出码 ").append(c.exitCode()).append("\n"));
        }
        sb.append("\n## 审查\n\n");
        s.findings.forEach(f -> sb.append("- [").append(CodingPrompts.label(f.severity())).append("] ").append(f.text())
                .append("（").append(f.state()).append("）\n"));
        return sb.append("\n由 SuperAgent 任务 ").append(task.id()).append(" 生成").toString();
    }

    /** The task's delivered result, as its output. */
    private static String output(Task task, CodingState s) {
        StringBuilder sb = new StringBuilder("## ").append(task.title()).append("\n\n");
        sb.append(s.deliveryNote == null ? "已完成" : s.deliveryNote);
        if (s.deliveryResult != null && s.deliveryResult.startsWith("http")) {
            sb.append("\n\n").append(s.deliveryResult);
        }
        sb.append("\n\n### 改动\n");
        s.files.forEach(f -> sb.append("- `").append(f.path()).append("` +").append(f.added()).append(" −").append(f.removed()).append("\n"));
        sb.append("\n### 验收标准\n");
        s.criteria.forEach(c -> sb.append(c.met() ? "- ✅ " : "- ⬜ ").append(c.text())
                .append(c.evidence() == null ? "" : "（" + c.evidence() + "）").append("\n"));
        if (!s.reviews.isEmpty()) {
            sb.append("\n### 审查和验收\n");
            s.reviews.forEach(r -> sb.append("- 第 ").append(r.round()).append(" 轮").append(r.kind().equals(ACCEPT) ? "验收" : "审查")
                    .append("（").append(r.model()).append("）：").append(r.passed() ? "通过" : r.blocking() + " 个问题交回修复").append("\n"));
            List<HarnessState.Finding> tips = s.findings.stream().filter(f -> f.severity().equals("low")).toList();
            if (!tips.isEmpty()) {
                sb.append("\n### 建议（没有要求修改）\n");
                tips.forEach(f -> sb.append("- ").append(f.text()).append(f.where() == null ? "" : "（" + f.where() + "）").append("\n"));
            }
        }
        CodingState.Round last = s.rounds.isEmpty() ? null : s.rounds.get(s.rounds.size() - 1);
        if (last != null) {
            sb.append("\n### 验证（第 ").append(last.round()).append(" 轮）\n");
            last.checks().forEach(c -> sb.append("- `").append(c.command()).append("` → ").append(c.exitCode() == 0 ? "通过" : "失败")
                    .append("\n"));
        }
        return sb.toString();
    }

    private Map<String, String> env() {
        String path = cliPaths == null ? System.getenv("PATH") : String.join(File.pathSeparator, cliPaths.searchPath());
        return Map.of("PATH", path == null ? "" : path);
    }

    /** A failure in the platform's own work (git, files) rather than the model's: another model would hit it too. */
    private static boolean platformFailure(Throwable e) {
        String m = e.getMessage() == null ? "" : e.getMessage();
        return e instanceof Git.GitException || e instanceof java.io.IOException
                || e instanceof java.io.UncheckedIOException
                // The CLI/transport ended the turn (killed at a budget, a dropped stream, a trashed context): a
                // stronger model won't fix it, so the failure must not move the task up a tier.
                || m.contains("Agent run failed") || m.contains("stop_reason") || m.contains("Stream closed")
                || m.contains("Autocompact is thrashing") || m.contains("执行被中断");
    }

    private static String firstLine(String text) {
        if (text == null || text.isBlank()) {
            return "";
        }
        String line = text.strip().lines().filter(l -> !l.isBlank()).findFirst().orElse("");
        return line.length() > 120 ? line.substring(0, 120) + "…" : line;
    }

    private static String seconds(long ms) {
        return ms < 60_000 ? String.format("%.1fs", ms / 1000.0) : (ms / 60_000) + "m" + (ms % 60_000 / 1000) + "s";
    }

    private static boolean sameRepo(String a, String b) {
        java.util.function.UnaryOperator<String> bare = r -> r.strip().replaceAll("/+$", "").replaceAll("\\.git$", "");
        return bare.apply(a).equals(bare.apply(b));
    }

    /** A repository named in a reply: an absolute path or a git address. */
    private static String repoIn(String text) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("(https?://[^\\s，。、；]+|(?<![\\w.])/[^\\s，。、；]+)").matcher(text);
        return m.find() ? m.group(1) : null;
    }

    private static String blank(String s) {
        return s == null || s.isBlank() ? null : s.strip();
    }
}
