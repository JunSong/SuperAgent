package com.superagent.plugin.api;

import com.superagent.core.task.Task;

import java.util.List;
import java.util.function.Function;

/**
 * A kind of task that splits its work into subtasks running side by side and sums up once they are all over (a
 * complex task). The platform does the mechanics: the subtasks and how many run at once, waking the task when they are
 * over, the tools to hand them out; the kind says what the task and its subtasks are told, and its limits.
 */
public interface SubtaskKind extends TaskKindPlugin {

    /** How many subtasks it may hand out, and how many run at once. */
    record Limits(int maxSubtasks, int maxParallel) {
    }

    /** A subtask once it is over: {@code output} its final reply, {@code error} why it failed. */
    record ChildResult(Task task, String output, String error) {
    }

    /** Its limits, from the company's values of its settings ({@code setting}: a key to its value). */
    Limits limits(Function<String, String> setting);

    /** At most this many summing-up rounds; the last one must conclude. */
    default int maxRounds() {
        return 3;
    }

    /** Its first turn: split the work ({@code brief}: what it was asked). */
    String plan(String brief, Limits limits);

    /** A subtask's first turn: one part of {@code parent}'s work. */
    String subtask(Task parent, String brief);

    /** What it is told once its subtasks are over: their results; {@code canAdd}: how many more it may hand out (0: conclude). */
    String summary(List<ChildResult> results, int round, int canAdd);

    /** Whether a message in its run is one of those (the platform's, not the user's): counting them counts the rounds. */
    boolean isSummary(String message);

    /** Whether its conclusion is checked like a general task's work before it is delivered. */
    default boolean checksConclusion() {
        return true;
    }
}
