package com.superagent.task.harness.worktype;

import com.superagent.core.task.Task;
import com.superagent.core.task.TaskModelChoice;
import com.superagent.plugin.api.HarnessHost;
import com.superagent.plugin.api.HarnessRun;
import com.superagent.plugin.api.HarnessState;
import com.superagent.plugin.api.HarnessState.Status;
import com.superagent.plugin.api.TaskHarness;
import com.superagent.task.harness.general.GeneralPrompts;
import com.superagent.task.harness.general.OutputChecks;
import com.superagent.worktypes.WorkType;
import com.superagent.worktypes.WorkTypeService;
import com.superagent.worktypes.WorkTypes;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Runs a task by its work type: the steps it names, each the way its action says (confirm with the user, do a part of
 * the work, write the deliverable and have the platform check it, have another model check it against the acceptance
 * list, deliver), each with the standards it names in front of the agent. The work type's text is kept with the task,
 * so changing the work type later doesn't change a run under way. All work happens in the task's own conversation;
 * only the review starts a new one, on another model.
 */
@Component
public class WorkTypeHarness implements TaskHarness {

    private static final Logger log = LoggerFactory.getLogger(WorkTypeHarness.class);

    public static final String KIND = "worktype";
    /** Where the run keeps its work type's name (the task list shows it). */
    public static final String NAME_KEY = "wt.name";
    static final String NAME = NAME_KEY, ID = "wt.id", SPACE = "wt.space", TEXT = "wt.text", REVISE = "wt.revise";
    private static final String INTRODUCED = "introduced", FIXES = "wt.fixes";
    /** How many times the platform's check sends a written document back before the review takes it as it is. */
    static final int WRITE_FIXES = 2;
    /** How many times the review sends the work back before the user decides. */
    static final int REVIEW_RETURNS = 2;
    private static final int STANDARD_CHARS = 16_000, NOTES_CHARS = 60_000;
    static final String EVIDENCE_NOTE = "证据", EVIDENCE_TEXT = "wt.evidence";

    /** The checks and review perspectives the plugins bring (the writing plugin's, for written documents). */
    private List<com.superagent.plugin.api.CheckProvider> checkProviders = List.of();
    private List<com.superagent.plugin.api.ReviewerProvider> reviewerProviders = List.of();

    @Autowired(required = false)
    public void setCheckProviders(List<com.superagent.plugin.api.CheckProvider> providers) {
        this.checkProviders = List.copyOf(providers);
    }

    @Autowired(required = false)
    public void setReviewerProviders(List<com.superagent.plugin.api.ReviewerProvider> providers) {
        this.reviewerProviders = List.copyOf(providers);
    }

    /** The review perspective by its name; null when no plugin brings it (the review takes none in particular). */
    private com.superagent.plugin.api.Reviewer reviewer(String name) {
        return name == null ? null : reviewerProviders.stream().flatMap(p -> p.reviewers().stream())
                .filter(r -> r.name().equals(name)).findFirst().orElse(null);
    }

    private String roleName(String name) {
        com.superagent.plugin.api.Reviewer r = reviewer(name);
        return r == null ? name : r.label();
    }

    private WorkTypeService workTypes; // null in tests that don't use work types

    @Autowired(required = false)
    public void setWorkTypes(WorkTypeService workTypes) {
        this.workTypes = workTypes;
    }

    @Override
    public String kind() {
        return KIND;
    }

    @Override
    public boolean usesTaskSession() {
        return true;
    }

    @Override
    public boolean reopens() {
        return true;
    }

    @Override
    public HarnessState start(Task task, String delivery) {
        return start(task, delivery, null);
    }

    /** {@code genre}: the work type's name (create_task's {@code work_type}). */
    @Override
    public HarnessState start(Task task, String delivery, String genre) {
        if (genre == null || genre.isBlank()) {
            throw new IllegalArgumentException("工作类型任务要指定用哪个工作类型（work_type，用 worktype_list 看有哪些）");
        }
        if (workTypes == null) {
            throw new IllegalStateException("work types are not available here");
        }
        WorkType w = workTypes.find(genre, task.createdBy()).orElseThrow(() -> new IllegalArgumentException(
                "没有叫「" + genre.strip() + "」的工作类型，或者它被停用了（用 worktype_list 看有哪些）"));
        String repo = task.repo() == null ? "" : task.repo().strip();
        if (w.repo() == WorkType.Repo.REQUIRED && repo.isEmpty()) {
            throw new IllegalArgumentException("「" + w.name() + "」要读代码：请给代码位置（repo，本机仓库路径；本机仓库要等「我的电脑」上线）");
        }
        if (w.repo() != WorkType.Repo.NONE && repo.contains("://")) {
            throw new IllegalArgumentException("「" + w.name() + "」只读本机仓库：代码位置请写本地路径，不要写 git 地址");
        }
        return state(w);
    }

    /** A new run's state: the work type's steps, its acceptance list as the checklist, and its text kept with the task. */
    static HarnessState state(WorkType w) {
        HarnessState s = new HarnessState();
        s.harness = KIND;
        s.steps = new ArrayList<>(w.steps().stream().map(st -> new HarnessState.Step(st.key(), st.name())).toList());
        s.criteria = new ArrayList<>(w.acceptance().stream().map(a -> new HarnessState.Criterion(a, false, null)).toList());
        s.deliverables = new ArrayList<>(w.deliverables().stream()
                .map(d -> new HarnessState.Deliverable(w.deliverable() == null ? d : w.deliverable(), d)).toList());
        s.roundLimit = REVIEW_RETURNS + 1;
        s.data.put(NAME, w.name());
        if (w.id() != null) {
            s.data.put(ID, w.id());
        }
        s.data.put(SPACE, w.space() == null ? "company" : w.space());
        s.data.put(TEXT, w.content());
        return s;
    }

    /** The work type the run was started with. */
    static WorkType workType(HarnessState s) {
        return WorkTypes.parse(s.data.get(ID), s.data.get(NAME), null, s.data.get(SPACE), false, true, false, s.data.get(TEXT));
    }

    @Override
    public void drive(HarnessRun run) {
        HarnessState s = run.state();
        WorkType w = workType(s);
        String reply = run.reply();
        if (s.finished() && reply != null) {
            // A message after delivery: another round from the writing (or the last working) step, with the user's words.
            s.hint = reply;
            redo(s, w);
            s.roundLimit = s.round + REVIEW_RETURNS; // the user's request gets its own rounds
            reply = null;
            run.save();
        }
        if (w.repo() != WorkType.Repo.NONE && s.repoRoot == null && run.task().repo() != null && !run.task().repo().isBlank()) {
            Path root;
            String why;
            try {
                root = repoRoot(run);
                why = "找不到代码位置 " + run.task().repo() + "：要是一个目录，并在允许的代码目录里";
            } catch (IllegalArgumentException e) { // no machine holds it: the shared Workers hold none (v0.4 §8)
                root = null;
                why = e.getMessage();
            }
            if (root != null) {
                s.repoRoot = root.toString();
                run.save();
            } else if (w.repo() == WorkType.Repo.REQUIRED) {
                HarnessState.Step first = s.current() == null ? s.steps.get(0) : s.current();
                // No stronger model reads a path that isn't there: the user fixes the path.
                run.fail(first, why, false);
                return;
            }
        }
        while (!run.settled()) {
            HarnessState.Step step = s.current();
            if (step == null) {
                run.finish(GeneralPrompts.output(run.task(), s, run.host().produced(run.task())));
                return;
            }
            if (run.cancelled()) {
                run.stopped(step);
                return;
            }
            String answer = reply != null && step.key.equals(s.waitingOn) ? reply : null;
            if (reply != null && answer == null) {
                s.hint = reply; // said while not asked: it still counts for the work
            }
            reply = null;
            WorkType.Step def = w.steps().stream().filter(x -> x.key().equals(step.key)).findFirst()
                    .orElseThrow(() -> new IllegalStateException("Unknown step " + step.key));
            try {
                switch (def.action()) {
                    case CONFIRM -> confirm(run, w, def, step, answer);
                    case WORK -> work(run, w, def, step, answer);
                    case WRITE -> write(run, w, def, step, answer);
                    case REVIEW -> review(run, w, def, step, answer);
                    case DELIVER -> {
                        run.begin(step);
                        run.done(step, "已交付");
                    }
                }
            } catch (com.superagent.core.error.NeedsUserException e) {
                run.waitFor(step, step.name + "这一步停下了：" + e.getMessage()); // no retry or stronger model fixes it
            } catch (RuntimeException e) {
                log.warn("task {}: work type step {} failed", run.task().id(), step.key, e);
                run.fail(step, step.name + "这一步出错：" + e.getMessage());
            }
        }
    }

    // --- the actions ---

    /** The agent puts together what the user should agree to; the task waits until they do (or runs on, on its own). */
    private void confirm(HarnessRun run, WorkType w, WorkType.Step def, HarnessState.Step step, String answer) {
        HarnessState s = run.state();
        if (answer != null && GeneralPrompts.approves(answer)) {
            run.done(step, "你已确认");
            return;
        }
        run.begin(step);
        String prompt = answer != null
                ? "用户的答复：\n" + answer + "\n\n按用户的意思改好，再请用户确认，格式和上次一样。"
                : WorkTypePrompts.step(w, def, standards(run, def), s.hint, shown(s.repoRoot)) + WorkTypePrompts.CONFIRM;
        s.hint = null;
        HarnessHost.Turn turn = turn(run, prompt, step.key);
        if (turn.cancelled()) {
            run.stopped(step);
            return;
        }
        s.data.put(WorkTypePrompts.OUT + step.key, turn.text());
        if (run.host().onItsOwn(run.task())) {
            run.done(step, "按推荐的做（不停下等确认）");
            return;
        }
        String ask = GeneralPrompts.asks(turn.text()) ? GeneralPrompts.question(turn.text()) : turn.text().strip();
        run.waitFor(step, WorkTypePrompts.withConfirmButton(ask), com.superagent.core.advancement.WaitKind.CONFIRM_PLAN, null);
    }

    /** A part of the work, in the task's conversation; it may stop to ask the user. */
    private void work(HarnessRun run, WorkType w, WorkType.Step def, HarnessState.Step step, String answer) {
        HarnessState s = run.state();
        run.begin(step);
        String prompt = answer != null ? "用户的答复：\n" + answer + "\n\n接着把这一步做完。" + WorkTypePrompts.WORK_END
                : WorkTypePrompts.step(w, def, standards(run, def), s.hint, shown(s.repoRoot))
                        + (def.evidence() ? WorkTypePrompts.EVIDENCE : "") + WorkTypePrompts.WORK_END;
        s.hint = null;
        HarnessHost.Turn turn = turn(run, prompt, step.key);
        if (turn.cancelled()) {
            run.stopped(step);
            return;
        }
        if (asked(run, step, turn)) {
            return;
        }
        s.data.put(WorkTypePrompts.OUT + step.key, turn.text());
        s.reply = turn.text();
        if (def.evidence()) {
            List<com.superagent.plugin.api.Evidence> log = evidence(run, turn.text());
            if (log.isEmpty()) {
                HarnessHost.Turn again = turn(run, WorkTypePrompts.EVIDENCE_AGAIN, step.key);
                if (again.cancelled()) {
                    run.stopped(step);
                    return;
                }
                log = evidence(run, again.text());
            }
            if (log.isEmpty()) {
                run.fail(step, "这一步要交证据日志（用 notes_submit 交「证据」笔记，### E1 | 类型 | 要点 这样的条目），两次都没有交上来");
                return;
            }
            run.done(step, log.size() + " 条证据 · " + GeneralPrompts.firstLine(turn.text()));
            return;
        }
        run.done(step, GeneralPrompts.firstLine(turn.text()));
    }

    /**
     * The deliverable: the agent writes it, then the platform checks what was handed over (the files, the sections, the
     * company's word list) and sends it back while there are fixes left; what still fails goes on to the review.
     */
    private void write(HarnessRun run, WorkType w, WorkType.Step def, HarnessState.Step step, String answer) {
        HarnessState s = run.state();
        run.begin(step, step.name + (s.round > 1 ? " · 第 " + s.round + " 轮" : ""));
        String revise = s.data.remove(REVISE);
        String prompt = answer != null ? "用户的答复：\n" + answer + "\n\n接着写完并交付。"
                : WorkTypePrompts.step(w, def, standards(run, def), s.hint, shown(s.repoRoot)) + WorkTypePrompts.write(w, revise);
        s.hint = null;
        HarnessHost.Turn turn = turn(run, prompt, step.key);
        if (turn.cancelled()) {
            run.stopped(step);
            return;
        }
        if (asked(run, step, turn)) {
            return;
        }
        s.reply = turn.text();
        int fixes = 0;
        while (true) {
            List<HarnessState.PlatformCheck> platform = platformChecks(run, w, def);
            platform.forEach(p -> run.note((!p.passed() ? "✕ " : p.warning() ? "⚠ " : "✓ ") + p.name() + "：" + p.detail()));
            List<String> issues = platform.stream().filter(p -> !p.passed()).map(p -> p.name() + "：" + p.detail()).toList();
            List<HarnessState.CheckRound> checks = new ArrayList<>(s.checks);
            checks.add(new HarnessState.CheckRound(s.round, Instant.now(), issues.isEmpty(), platform, null, null, issues));
            s.checks = checks;
            run.save();
            if (issues.isEmpty()) {
                run.done(step, "平台核对通过" + (fixes > 0 ? "（改了 " + fixes + " 次）" : ""));
                return;
            }
            if (fixes >= WRITE_FIXES) {
                run.note("平台核对改了 " + fixes + " 次仍有问题，交给评审一起看");
                run.done(step, "平台核对未全部通过");
                return;
            }
            fixes++;
            s.data.put(FIXES, String.valueOf(fixes));
            run.tell("平台核对没通过（" + String.join("；", issues.stream().limit(3).toList()) + "），正在修改");
            HarnessHost.Turn fix = turn(run, WorkTypePrompts.fix(issues), step.key);
            if (fix.cancelled()) {
                run.stopped(step);
                return;
            }
            s.reply = fix.text();
        }
    }

    /** Another model, in a new conversation, checks the work against the acceptance list; failures go back to be redone. */
    private void review(HarnessRun run, WorkType w, WorkType.Step def, HarnessState.Step step, String answer) {
        HarnessState s = run.state();
        if (answer != null) {
            if (GeneralPrompts.approves(answer)) {
                run.note("你确认照现在的样子交付");
                run.done(step, "你确认交付");
            } else {
                s.hint = answer;
                redo(s, w);
                s.roundLimit = s.round + REVIEW_RETURNS;
                run.save();
            }
            return;
        }
        run.begin(step, step.name + (s.round > 1 ? " · 第 " + s.round + " 轮" : ""));
        Task task = run.task();
        List<HarnessHost.Produced> produced = run.host().produced(task);
        HarnessHost.Model model = reviewer(run);
        String checker = model != null ? model.model() : task.model();
        List<String> roles = def.reviewers().isEmpty() ? java.util.Collections.singletonList(null) : def.reviewers();
        List<HarnessState.Criterion> criteria = s.criteria;
        List<String> issues = new ArrayList<>();
        boolean passed = true;
        boolean first = true;
        for (String role : roles) {
            run.note("独立评审" + (role == null ? "" : "（" + roleName(role) + "）") + "：新会话"
                    + (checker == null ? "" : " · " + checker));
            // A new conversation for every perspective: none sees how the work came about, or what another reviewer said.
            HarnessHost.Turn turn = run.reviewTurn(model, GeneralPrompts.check(task.title(), s, produced, s.reply)
                    + WorkTypePrompts.role(reviewer(role), shown(s.repoRoot), notes(run)) + WorkTypePrompts.review(w, def),
                    UUID.randomUUID().toString(), step.key);
            if (turn.cancelled()) {
                run.stopped(step);
                return;
            }
            GeneralPrompts.Review r = GeneralPrompts.parseReview(turn.text(), s.criteria);
            criteria = both(criteria, r.criteria(), first);
            first = false;
            passed &= r.passed();
            String prefix = role == null ? "" : "【" + roleName(role) + "】";
            r.issues().forEach(i -> issues.add(prefix + i));
        }
        GeneralPrompts.Review r = new GeneralPrompts.Review(criteria, passed ? "PASS" : "FAIL", passed, issues);
        s.criteria = r.criteria();
        List<HarnessState.CheckRound> checks = new ArrayList<>(s.checks);
        checks.add(new HarnessState.CheckRound(s.round, Instant.now(), r.passed(), List.of(), r.verdict(),
                checker + (def.reviewers().isEmpty() ? "" : " · " + String.join("、", def.reviewers().stream().map(this::roleName).toList())),
                r.issues()));
        s.checks = checks;
        run.save();
        if (r.passed()) {
            run.done(step, "第 " + s.round + " 轮通过");
            return;
        }
        if (s.round < s.roundLimit) {
            run.tell("评审第 " + s.round + " 轮没通过（" + String.join("；", r.issues().stream().limit(3).toList())
                    + "），退回修改，改完重新评审");
            s.data.put(REVISE, String.join("\n", r.issues()));
            redo(s, w);
            run.save();
            return;
        }
        if (run.host().onItsOwn(task)) {
            run.note("评审 " + s.round + " 轮仍未通过，按现在的样子交付并列出问题");
            run.done(step, "未通过，照现状交付");
        } else {
            run.waitFor(step, GeneralPrompts.stuck(s, r.issues()), com.superagent.core.advancement.WaitKind.CHECK_EXHAUSTED, GeneralPrompts.ANOTHER_ROUND);
        }
    }

    // --- helpers ---

    /**
     * A criterion is met only when every perspective found it met; the evidence kept is the first reviewer's, or the one
     * that found it unmet. {@code first}: {@code judged} is the first verdict (it replaces the unjudged list).
     */
    private static List<HarnessState.Criterion> both(List<HarnessState.Criterion> sofar, List<HarnessState.Criterion> judged,
                                                     boolean first) {
        if (first || sofar.size() != judged.size()) {
            return judged;
        }
        List<HarnessState.Criterion> out = new ArrayList<>();
        for (int i = 0; i < sofar.size(); i++) {
            HarnessState.Criterion a = sofar.get(i), b = judged.get(i);
            out.add(a.met() && !b.met() ? b : a);
        }
        return out;
    }

    /**
     * The platform's own checks on what was handed over. A writing step that names {@code checks} also gets the writing
     * flow's document checks (its sections, the word list, links, numbers against the notes, evidence ids…); without
     * them, the files, the company's word list and the required sections.
     */
    private List<HarnessState.PlatformCheck> platformChecks(HarnessRun run, WorkType w, WorkType.Step def) {
        Task task = run.task();
        HarnessState s = run.state();
        List<HarnessHost.Produced> produced = run.host().produced(task);
        boolean documentChecks = !def.checks().isEmpty();
        List<HarnessState.PlatformCheck> out = new ArrayList<>(OutputChecks.run(s.deliverables, produced, run.host().materials(task),
                s.reply, documentChecks ? null : run.host().styleLexicon()));
        String document = WorkTypePrompts.document(produced);
        if (!documentChecks) {
            if (!def.sections().isEmpty()) {
                out.add(WorkTypePrompts.sections(def.sections(), document));
            }
            return out;
        }
        if (document == null) {
            out.add(new HarnessState.PlatformCheck("文档", false, "没有找到交付的文档"));
            return out;
        }
        java.util.Set<String> delivered = new java.util.HashSet<>(produced.stream().map(HarnessHost.Produced::name).toList());
        com.superagent.plugin.api.CheckInput in = new com.superagent.plugin.api.CheckInput(w.name(), document, notes(run),
                p -> delivered.contains(Path.of(p).getFileName().toString()), // what the reader gets is what was delivered
                evidence(run, null), s.repoRoot == null ? null : Path.of(s.repoRoot), def.sections(), def.standards(), hasEvidence(w),
                w.repo() == WorkType.Repo.REQUIRED, run.host().styleLexicon());
        // Each plugin runs the ones of the step's checks it brings; a name no plugin brings any more is said so.
        java.util.Set<String> left = new java.util.LinkedHashSet<>(def.checks());
        for (com.superagent.plugin.api.CheckProvider provider : checkProviders) {
            java.util.Set<String> mine = new java.util.LinkedHashSet<>(left);
            mine.retainAll(provider.checks().keySet());
            if (!mine.isEmpty()) {
                out.addAll(provider.run(mine, in));
                left.removeAll(mine);
            }
        }
        left.forEach(name -> out.add(new HarnessState.PlatformCheck(name, true, "没有装提供这项检查的插件，跳过", true)));
        return out;
    }

    private static boolean hasEvidence(WorkType w) {
        return w.steps().stream().anyMatch(WorkType.Step::evidence);
    }

    /** What the agent noted along the way (the notes it handed in, and each step's answer): what numbers and facts are checked against. */
    static String notes(HarnessRun run) {
        StringBuilder sb = new StringBuilder();
        run.host().notes(run.task()).forEach((name, content) -> sb.append("\n## ").append(name).append("\n").append(content));
        run.state().data.entrySet().stream().filter(e -> e.getKey().startsWith(WorkTypePrompts.OUT))
                .forEach(e -> sb.append("\n").append(e.getValue()));
        String all = sb.toString();
        return all.length() > NOTES_CHARS ? all.substring(0, NOTES_CHARS) : all;
    }

    /** The evidence log: the 证据 note handed in, else what the agent answered ({@code answer}). */
    private static List<com.superagent.plugin.api.Evidence> evidence(HarnessRun run, String answer) {
        String handed = run.host().notes(run.task()).get(EVIDENCE_NOTE);
        if (handed != null) {
            List<com.superagent.plugin.api.Evidence> log = com.superagent.plugin.api.EvidenceLog.parse(handed);
            if (!log.isEmpty()) {
                return log;
            }
        }
        String kept = run.state().data.get(EVIDENCE_TEXT);
        String text = answer != null ? answer : kept;
        List<com.superagent.plugin.api.Evidence> log = text == null ? List.of() : com.superagent.plugin.api.EvidenceLog.parse(text);
        if (answer != null && !log.isEmpty()) {
            run.state().data.put(EVIDENCE_TEXT, answer);
        }
        return log;
    }

    /**
     * A local repository the task may read: a directory under the code directories of the machine the host gives for
     * it. None given (no machine holds a local repository) is an {@link IllegalArgumentException} saying so.
     */
    static Path repoRoot(HarnessRun run) {
        String repo = run.task().repo().strip();
        if (repo.contains("://")) {
            return null;
        }
        HarnessHost.CodeMachine on = run.host().codeMachine(run.task(), repo);
        // Looked at on the machine that holds it (a Worker, an employee's computer), never this server's disk.
        com.superagent.core.workspace.WorkspaceRef machine = com.superagent.core.workspace.WorkspaceRef.machine(
                on.worker() == null ? com.superagent.core.workspace.WorkspaceRef.LOCAL : on.worker());
        com.superagent.core.workspace.WorkspaceFiles files = com.superagent.runtime.workspace.Workspaces.files();
        try {
            String real = files.realPath(machine, repo).orElse(null);
            if (real == null || !files.stat(machine, real).map(com.superagent.core.workspace.WorkspaceFiles.Entry::directory)
                    .orElse(false)) {
                return null;
            }
            if (!on.codeRoots().isEmpty() && on.codeRoots().stream().noneMatch(r -> under(files, machine, real, r))) {
                return null;
            }
            // Named with its machine, so the checks that read it (code references) reach it there.
            return Path.of(on.worker() == null ? real : new com.superagent.core.workspace.WorkspaceRef(on.worker(), real).text());
        } catch (java.io.IOException e) {
            return null;
        }
    }

    /** {@code real} lies in {@code root} (a code directory on that machine), the root taken as it really is. */
    private static boolean under(com.superagent.core.workspace.WorkspaceFiles files,
                                 com.superagent.core.workspace.WorkspaceRef machine, String real, Path root) {
        try {
            return files.realPath(machine, root.toString()).map(r -> Path.of(real).startsWith(Path.of(r))).orElse(false);
        } catch (java.io.IOException | IllegalArgumentException e) {
            return false; // a root no longer there allows nothing
        }
    }

    /** The repository as the agent on its machine sees it: the path alone, without the machine it's on. */
    private static String shown(String repoRoot) {
        return repoRoot == null ? null : com.superagent.core.workspace.WorkspaceRef.of(repoRoot).root();
    }

    /** The standards the step names, as their text; one that isn't there (switched off, renamed) is left out and noted. */
    private Map<String, String> standards(HarnessRun run, WorkType.Step def) {
        if (def.standards().isEmpty() || workTypes == null) {
            return Map.of();
        }
        Map<String, String> found = workTypes.standards(def.standards(), run.task().createdBy());
        def.standards().stream().filter(n -> found.keySet().stream().noneMatch(k -> k.equalsIgnoreCase(n.strip())))
                .forEach(n -> run.note("规范「" + n + "」没找到或已停用，这一步不带它"));
        Map<String, String> clipped = new java.util.LinkedHashMap<>();
        found.forEach((k, v) -> clipped.put(k, v.length() > STANDARD_CHARS ? v.substring(0, STANDARD_CHARS) + "\n…（后面略）" : v));
        return clipped;
    }

    /** Who reviews; a new pick goes into the task's 「模型选择」. Null: the task's own model. */
    private static HarnessHost.Model reviewer(HarnessRun run) {
        HarnessState s = run.state();
        TaskModelChoice choice = run.host().reviewer(run.task()).filter(c -> c.model() != null).orElse(null);
        if (choice == null) {
            return null;
        }
        if (!choice.model().equals(s.reviewerModel)) {
            run.host().recordChoice(choice);
            s.reviewerModel = choice.model();
            s.reviewerCli = choice.cli();
            run.note("评审用 " + choice.model() + "：" + choice.reasoning());
        }
        return new HarnessHost.Model(choice.model(), choice.cli());
    }

    /**
     * A turn in the task's own session. A conversation that hasn't had this task yet (its first, a fresh one after a
     * failure, or a reused one that held other tasks) is given the brief first.
     */
    private static HarnessHost.Turn turn(HarnessRun run, String prompt, String label) {
        HarnessState s = run.state();
        boolean first = !s.conversationStarted;
        boolean introduced = s.conversation != null && s.conversation.equals(s.data.get(INTRODUCED));
        String full = introduced ? prompt.strip() : run.host().brief(run.task(), first) + "\n\n" + prompt;
        HarnessHost.Turn t = run.turn(full, s.conversation, first, label);
        s.conversationStarted = true;
        if (s.conversation != null) {
            s.data.put(INTRODUCED, s.conversation);
        }
        run.save();
        return t;
    }

    /** The agent stopped to ask: the task waits on the user, unless it runs on its own (then its question is its answer). */
    private static boolean asked(HarnessRun run, HarnessState.Step step, HarnessHost.Turn turn) {
        if (!GeneralPrompts.asks(turn.text()) || run.host().onItsOwn(run.task())) {
            return false;
        }
        run.waitFor(step, GeneralPrompts.question(turn.text()), com.superagent.core.advancement.WaitKind.QUESTION, null);
        return true;
    }

    /** Another round: from the writing step (or, without one, the last working step) on, everything runs again. */
    static void redo(HarnessState s, WorkType w) {
        String from = w.steps().stream().filter(st -> st.action() == WorkType.Action.WRITE).map(WorkType.Step::key).findFirst()
                .orElseGet(() -> w.steps().stream().filter(st -> st.action() == WorkType.Action.WORK).map(WorkType.Step::key)
                        .reduce((a, b) -> b).orElse(w.steps().get(0).key()));
        boolean after = false;
        for (HarnessState.Step st : s.steps) {
            after |= st.key.equals(from);
            if (after) {
                st.status = Status.PENDING;
                st.startedAt = null;
                st.finishedAt = null;
                st.note = null;
            }
        }
        s.round++;
        s.waitingOn = null;
    }
}
