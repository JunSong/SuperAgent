package com.superagent.core.requirement;

import java.util.List;
import java.util.Optional;

/**
 * What the task side needs from requirements without knowing the requirement module: tie a new task to a requirement
 * within its scope, and read which one a task is for. Absent (null) where requirements aren't wired.
 */
public interface RequirementTaskLinks {

    /** Throws unless the scope has this requirement and it may have work done for it (approved); before a task is made. */
    void check(String scopeId, String key);

    /**
     * Ties the task to the requirement {@code key} (#12 or "12", or an external key) of the scope (empty for the company pool). Returns the requirement's tags, which the task takes on.
     */
    List<String> link(String taskId, String scopeId, String key, String actor);

    /** The requirements the task is for, as shown ("#12", an external key), in the order they were linked. */
    List<String> labelsOf(String taskId);

    /**
     * What the task is for, in full: each requirement's title and description, in the order they were linked. So a run
     * reads the requirements where they live instead of whatever a chat copied into the task's brief. Empty when the
     * task has no requirement.
     */
    default Optional<String> textOf(String taskId) {
        return Optional.empty();
    }

    /** "projectId|key" of each requirement the task is for (projectId empty for the company pool), in link order. */
    default List<String> linksOf(String taskId) {
        return List.of();
    }

    /** The title of each requirement the task is for, in the order they were linked. */
    default List<String> titlesOf(String taskId) {
        return List.of();
    }
}
