package com.superagent.plugin.api;

import com.superagent.core.chat.Cancellation;
import com.superagent.core.task.Task;
import com.superagent.core.task.TaskStatus;

import java.math.BigDecimal;
import java.nio.file.Path;

/** What a harness asks of the task service: run an agent turn, record what it did, and settle the task. */
public interface HarnessHost {

    /** The company's word list for checking the Markdown a task hands over; null = no text check. */
    /**
     * Whether the user's "confirm for me" rules let SuperAgent confirm this on their behalf (it is recorded and the
     * user told). False when the feature is off, not allowed for this type, or anything is unclear: ask the person.
     */
    default boolean proxyConfirm(Task task, com.superagent.core.proxyconfirm.ConfirmType type, java.util.Map<String, Object> facts) {
        return proxyDecide(task, type, facts).confirmed();
    }

    /** As {@link #proxyConfirm}, with the reason when SuperAgent was asked to and handed it back (null reason: it wasn't asked). */
    default com.superagent.core.proxyconfirm.ProxyConfirmGate.Decision proxyDecide(Task task,
            com.superagent.core.proxyconfirm.ConfirmType type, java.util.Map<String, Object> facts) {
        return com.superagent.core.proxyconfirm.ProxyConfirmGate.Decision.refer(null);
    }

    default com.superagent.core.writing.StyleLexicon styleLexicon() {
        return null;
    }

    /** One agent turn in {@code dir} on conversation {@code conversation} ({@code first}: start it), shown under {@code label}. */
    Turn turn(Task task, String prompt, String conversation, boolean first, String label, Cancellation cancellation);

    /** The task now works in {@code dir} (its worktree or clone); returns it updated. */
    Task workIn(Task task, String dir);

    void progress(Task task, int percent);

    /** A line in the task's run log that everyone watching sees (a step starting, a check failing…). */
    void note(Task task, String text);

    /** A question for the user that the task now waits on (shown with a continue button). */
    void ask(Task task, String text);

    /** A milestone for the chat that set the task off (a fix round under way, …): what the user would want to know. */
    void tell(Task task, String text);

    void save(Task task, HarnessState state);

    /** Ends the run: done (with the delivery as output), waiting on the user, failed or stopped. */
    void settle(Task task, TaskStatus status, int progress, String output, String error);

    /** {@code repeated}: it stops on the same question it stopped on last time, which the user was already told about. */
    default void settle(Task task, TaskStatus status, int progress, String output, String error, boolean repeated) {
        settle(task, status, progress, output, error);
    }

    /**
     * {@code escalate}: a failure may move the task up to a stronger model; false when the model is not what failed
     * (the platform's own work, such as transcription).
     */
    default void settle(Task task, TaskStatus status, int progress, String output, String error, boolean repeated,
                        boolean escalate) {
        settle(task, status, progress, output, error, repeated);
    }

    /** The owner's token for a connector they authorized (GitHub, GitLab), if any. */
    java.util.Optional<String> connectorToken(String connectorId, String owner);

    /** The site the owner's authorization of a connector is bound to (GitLab: the address its token was made on). */
    java.util.Optional<String> connectorSite(String connectorId, String owner);

    /** Where a company's task clones and worktrees live. */
    java.nio.file.Path workRoot();

    /**
     * Where a coding task's repository and worktree are. {@code worker}: the Worker (null: this server);
     * {@code workRoot}: where its worktrees go, as text naming that machine; {@code codeRoots}: the code directories
     * allowed there (paths on that machine).
     */
    record CodeMachine(String worker, String workRoot, java.util.List<java.nio.file.Path> codeRoots, String name) {
        /** {@code name}: the Worker's, as people know it (null: this server, or not known). */
        public CodeMachine(String worker, String workRoot, java.util.List<java.nio.file.Path> codeRoots) {
            this(worker, workRoot, codeRoots, null);
        }
    }

    /**
     * The machine for a task's code, by the company's setting: {@code localPath}, a repository path the user gave (it
     * must be on that machine), else null for one to clone. {@code task} is null when checking one not yet made.
     * Without Workers: this server.
     */
    default CodeMachine codeMachine(Task task, String localPath) {
        return new CodeMachine(null, workRoot().toString(), java.util.List.of());
    }

    /** {@link #codeMachine} for a task {@code owner} is about to make (its precheck): their computer for a local path. */
    default CodeMachine codeMachineFor(String owner, String localPath) {
        return codeMachine(null, localPath);
    }

    /** Whether the machine {@code path} is on can take runs now (not gone, revoked or draining). */
    default boolean machineUp(String path) {
        return true;
    }

    record Turn(String text, BigDecimal cost, boolean cancelled, boolean hitBudget) {
        public Turn(String text, BigDecimal cost, boolean cancelled) {
            this(text, cost, cancelled, false);
        }
    }

    // --- the review loop: another model looks at the work ---

    /**
     * A turn on {@code model} (null: the task's own) in a conversation that starts now, in the task's directory: a
     * review that never saw how the work came about.
     */
    default Turn reviewTurn(Task task, Model model, String prompt, String conversation, String label, Cancellation c) {
        return reviewTurn(task, model, prompt, conversation, label, 0, c);
    }

    /**
     * As above, with a budget of {@code maxTools} tool calls (0: none): past it the turn is ended on its own and its
     * {@link Turn#hitBudget()} says so, so the caller can ask for the conclusion in the same conversation.
     */
    default Turn reviewTurn(Task task, Model model, String prompt, String conversation, String label, int maxTools,
                            Cancellation c) {
        return reviewTurn(task, model, prompt, conversation, label, c); // hosts that don't spend a budget keep working
    }

    /** Who reviews the task's work: another model than the one it runs on where there is one. Empty: its own. */
    default java.util.Optional<com.superagent.core.task.TaskModelChoice> reviewer(Task task) {
        return java.util.Optional.empty();
    }

    /** Keeps a model decision in the task's 「模型选择」. */
    default void recordChoice(com.superagent.core.task.TaskModelChoice choice) {
    }

    /** What the task has spent so far (USD). */
    default BigDecimal spend(Task task) {
        return task.spend() == null ? BigDecimal.ZERO : task.spend();
    }

    /** The company's value of one of a plugin's settings ({@code kind}: the plugin's task kind), or its default. */
    default String setting(String kind, String key) {
        return null;
    }

    // --- what the general flow needs besides ---

    /**
     * A turn on {@code model} instead of the task's own (null: the task's), in a conversation of its own that starts
     * now: an independent check that never saw how the work came about.
     */
    default Turn turnOn(Task task, Model model, String prompt, String conversation, String label, Cancellation cancellation) {
        return turn(task, prompt, conversation, true, label, cancellation);
    }

    /**
     * A turn on {@code model} (null: the task's own) in {@code conversation}, starting it when {@code first}: a step
     * that does the work on a cheaper model than the task's own (a fix round), unlike {@link #turnOn}, which is a
     * judging turn that may only read.
     */
    default Turn turnOn(Task task, Model model, String prompt, String conversation, boolean first, String label,
                        Cancellation cancellation) {
        // A host that can't run a turn on another model does the work on the task's own instead of refusing it.
        return turn(task, prompt, conversation, first, label, cancellation);
    }

    /** As above, ended by the platform after {@code maxTools} tool calls (0: no budget); see {@link Turn#hitBudget()}. */
    default Turn turnOn(Task task, Model model, String prompt, String conversation, boolean first, String label,
                        int maxTools, Cancellation cancellation) {
        return turnOn(task, model, prompt, conversation, first, label, cancellation);
    }

    /** The cheaper model the task's work is checked on; empty: the task's own model. */
    default java.util.Optional<Model> checkerModel(Task task) {
        return java.util.Optional.empty();
    }

    /**
     * The cheaper model that fixes a failed verification: the failing command points at where to look, so it is a much
     * narrower job than developing. Null: the task's own model (nothing cheaper can run, or nothing should).
     */
    default Model fixerModel(Task task) {
        return null;
    }

    /** The cheaper model that writes the spec (planning, not the product); null: the task's own model. */
    default Model plannerModel(Task task) {
        return null;
    }

    /** The task's brief as its first turn is given it (in a conversation that may hold earlier tasks: {@code first} false). */
    default String brief(Task task, boolean first) {
        return task.brief();
    }

    /**
     * The requirement this task is for, as the requirement space holds it now (title and description); null when it
     * has none. Read where it lives instead of trusting what a chat copied into the brief.
     */
    default String requirement(Task task) {
        return null;
    }

    /** Whether the task runs without stopping for the user (a complex task and its subtasks). */
    default boolean onItsOwn(Task task) {
        return false;
    }

    /** The files the task handed over (file_write / file_push), with the text of the ones that have text. */
    default java.util.List<Produced> produced(Task task) {
        return java.util.List.of();
    }

    /** Whether the task got at its materials: the ones it was given that it never fetched, the links it couldn't read. */
    default Materials materials(Task task) {
        return new Materials(java.util.List.of(), java.util.List.of(), java.util.List.of());
    }

    /** What the task's agent noted along the way and handed in with notes_submit, name → content (v0.4 §3). */
    default java.util.Map<String, String> notes(Task task) {
        return java.util.Map.of();
    }

    /** The project the task was made in. */
    default java.util.Optional<String> projectOf(Task task) {
        return java.util.Optional.empty();
    }

    /** How the work is coming along: in the task's own log only, the chat it came from isn't told each round. */
    default void progressNote(Task task, String text) {
        tell(task, text);
    }

    /** Where the repositories registered in the task's project are; null when it was made in none. */
    default java.util.List<String> projectRepos(Task task) {
        return null;
    }

    /** What the platform spent on the task outside an agent turn (a transcription), added to its cost. */
    default void spent(Task task, BigDecimal usd) {
    }

    record Model(String model, String cli) {
    }

    /** {@code text}: the start of its content when it is text (null otherwise). */
    record Produced(String id, String name, String mimeType, long size, String text) {
    }

    /** {@code given}: the material files the task was given; {@code unfetched}: those it never took; {@code unreadable}: links. */
    record Materials(java.util.List<String> given, java.util.List<String> unfetched, java.util.List<String> unreadable) {
    }
}
