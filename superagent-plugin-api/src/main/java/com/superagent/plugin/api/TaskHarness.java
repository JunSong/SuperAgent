package com.superagent.plugin.api;

import com.superagent.core.task.Task;

/**
 * A kind of task that runs as fixed steps (a coding task's intake, spec, develop, verify, review, delivery): how each
 * is done and how the platform judges it, its state and what the task page shows of it. The agent does the work; the
 * harness decides whether a step passed, from what it can check itself, never from the agent's own account of its work.
 */
public interface TaskHarness extends TaskKindPlugin {

    /** The class its state is kept as: {@link HarnessState} or a subclass with the flow's own record. */
    default Class<? extends HarnessState> stateType() {
        return HarnessState.class;
    }

    /** What the task page shows of its own record, besides the steps, checks and findings every flow has. */
    default java.util.Map<String, Object> view(HarnessState state) {
        return java.util.Map.of();
    }

    /**
     * A piece of its record too big for the page to load at once, fetched when the user opens it (a coding task's diff
     * of one file: {@code name} "diff", {@code arg} the path); null when it has no such piece.
     */
    default String part(HarnessState state, String name, String arg) {
        return null;
    }

    /**
     * The parts worth keeping outside the state JSON (one diff per file for a coding task): written beside the state,
     * so the page's state stays small. Empty when nothing is kept apart.
     */
    default java.util.Map<String, String> parts(HarnessState state) {
        return java.util.Map.of();
    }

    /** Puts {@link #parts(HarnessState)} back on a state read from storage, before a part is looked up. */
    default HarnessState withParts(HarnessState state, java.util.Map<String, String> parts) {
        return state;
    }


    /** On shutdown: waits up to {@code millis} for work it must not leave half done (a merge); whether it did. */
    default boolean awaitIdle(long millis) {
        return true;
    }

    /** A new task's state: its steps, all pending, and what it was set up with. */
    HarnessState start(Task task, String delivery);

    /** {@code genre}: what the creator asked for (a writing task's genre); flows that have none ignore it. */
    default HarnessState start(Task task, String delivery, String genre) {
        return start(task, delivery);
    }

    /** Everything the task was set up with, including a kind's own choice (a coding task's change size). */
    default HarnessState start(Task task, TaskParams params) {
        return start(task, params.delivery(), params.workType());
    }

    /**
     * Runs from the current step until the task is done, waits on the user, fails or is stopped; settles the task
     * through {@link HarnessRun}. {@link HarnessRun#reply()} is what the user sent, when they answered a wait.
     */
    void drive(HarnessRun run);

    /**
     * Whether it runs in the task's own (pooled) session rather than a workspace it sets up itself. Such a flow only
     * takes tasks created with its state: an older task of the kind keeps running as it did.
     */
    default boolean usesTaskSession() {
        return false;
    }

    /** Whether a message after delivery reopens the work (rather than being told to start a follow-up task). */
    default boolean reopens() {
        return false;
    }

    /**
     * Before an interrupted run (a restart, a dead run) is picked up again: repairs what it may have left half done,
     * e.g. a merge stopped midway. Only touches what this task did; anything else is reported to the user.
     */
    default void afterRestart(Task task, HarnessState state, HarnessHost host) {
    }

    /** Cleans up what a deleted task left behind (a worktree, a clone). */
    default void discard(HarnessState state) {
    }

    /**
     * Before a task of this kind is created: an {@link IllegalArgumentException} for anything that would only stop it
     * later (a path, a branch, a missing authorization), so the user fixes it in the chat instead.
     */
    default void precheck(TaskParams params, String owner, HarnessHost host) {
    }

    /** Whether a reply means "go on" in this flow's terms (a coding task's 「继续」「确认交付」). */
    default boolean approvesReply(String reply) {
        return false;
    }

    /** Whether the step this task waits on takes the whole reply as its note (an instruction), not only a yes. */
    default boolean takesUserNote(String waitingOn) {
        return false;
    }

    /** Whether a reply also asks or requires something else, so a bare yes must not be taken past it. */
    default boolean holdsRequirement(String reply) {
        return false;
    }

    /** Where this kind may work for {@code owner} (a coding task's repositories and directories); null: not asked. */
    default String targets(String owner, String agentId) {
        return null;
    }
}
