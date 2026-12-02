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

    /** The requirement the task is for, as shown ("#12"), if any. */
    Optional<String> labelOf(String taskId);
}
