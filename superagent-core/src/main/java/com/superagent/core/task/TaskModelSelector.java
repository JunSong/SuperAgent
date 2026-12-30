package com.superagent.core.task;

import java.util.Optional;

/**
 * Picks the model a task runs on: good enough for the job, as cheap as can be. Cost is what this is for, so a task
 * starts on the cheapest model judged able to do it, and moves up only when that model fails. Implemented by the
 * cost module; tasks only see this. Only in use while model tiers are on.
 */
public interface TaskModelSelector {

    boolean enabled();

    /** The routing rule set and tier boundaries in force now; null when this selector keeps no such version. */
    default String rulesVersion() {
        return null;
    }

    /** Runnable, enabled models open to tasks; null means this selector does not provide an allowlist. */
    default java.util.List<ModelOption> taskModels() { return null; }

    record ModelOption(String model, String cli) { }

    /**
     * Judges the task about to run and picks its model; never empty while enabled and some model can run (when the
     * judging fails the result says so and falls back to the default tier). Takes a while: it asks a model.
     */
    Optional<TaskModelChoice> choose(Task task);

    /** The next model up after the task failed on its current one; empty when there's nothing stronger to try. */
    Optional<TaskModelChoice> escalate(Task task, String failure);

    /**
     * The model for work that has to be done well rather than cheaply (a complex task's plan and conclusion): the
     * default model, without judging. Empty when there's nothing to say (then {@link #choose} runs as usual).
     */
    default Optional<TaskModelChoice> strongest(Task task) {
        return Optional.empty();
    }

    /** What a second model looks at a task's work for. */
    enum ReviewPurpose {
        /** Reviewing code and accepting it against its spec: the strongest model, from another vendor where possible. */
        REVIEW,
        /** Checking a plain task's output: easier, so the cheapest other model. */
        CHECK
    }

    /**
     * How a task's recent review rounds went, so a reviewer can be strengthened when work keeps coming back:
     * {@code failedInARow} consecutive reviews that did not pass, {@code lastBlocking} the bug-level issues the latest
     * one listed. Two failed reviews in a row, or one review listing two or more bug-level issues, asks for a stronger
     * reviewer for the next round.
     */
    record ReviewSignal(int failedInARow, int lastBlocking) {
        public static final ReviewSignal NONE = new ReviewSignal(0, 0);

        public boolean escalate() {
            return failedInARow >= 2 || lastBlocking >= 2;
        }

        /** Why the next review is strengthened, for the choice shown in the task. */
        public String because() {
            if (failedInARow >= 2 && lastBlocking >= 2) {
                return "连续 " + failedInARow + " 次审查打回（最近一次 " + lastBlocking + " 个 bug 级问题）";
            }
            if (failedInARow >= 2) {
                return "连续 " + failedInARow + " 次审查打回";
            }
            return "一次审查打回且列出 " + lastBlocking + " 个 bug 级问题";
        }
    }

    /**
     * The model that looks at the work {@code task} did on its own model ({@link Task#model()}): never that one while
     * any other can run (on one of {@code runnableClis}); within the fixed models when the admin holds tasks to those.
     * The task's own model only when it is the only one, and the reason says so. Empty when nothing can be said.
     */
    default java.util.Optional<TaskModelChoice> reviewer(Task task, ReviewPurpose purpose, java.util.Set<String> runnableClis) {
        return java.util.Optional.empty();
    }

    /**
     * As above, told how earlier review rounds went: a review that keeps being sent back (or one that found several
     * bug-level issues) goes to a stronger reviewer. Selectors without this information keep their usual reviewer.
     */
    default java.util.Optional<TaskModelChoice> reviewer(Task task, ReviewPurpose purpose, java.util.Set<String> runnableClis,
                                                         ReviewSignal review) {
        return reviewer(task, purpose, runnableClis);
    }

    /** The model that checks a plain task's output: the cheapest other model (see {@link #reviewer}, CHECK). */
    default Optional<TaskModelChoice> checker(Task task, java.util.Set<String> runnableClis) {
        return reviewer(task, ReviewPurpose.CHECK, runnableClis);
    }

    /**
     * The model that writes a task's spec: planning reads the code and writes criteria, it doesn't write the product,
     * so a cheaper model does it well enough. Empty: the task's own model (when nothing cheaper can run).
     */
    default Optional<TaskModelChoice> planner(Task task, java.util.Set<String> runnableClis) {
        return Optional.empty();
    }

    /**
     * The model that fixes a failed verification: the failing command already points at the file and line, so it is a
     * narrow job a standard model does well — and it repeats (a failed check, a fix, another check), which is where the
     * money went. Empty: the task's own model (nothing cheaper can run, or nothing should).
     */
    default Optional<TaskModelChoice> fixer(Task task, java.util.Set<String> runnableClis) {
        return Optional.empty();
    }
}
