package com.superagent.core.task;

import java.util.Optional;

/** The task turns running on Workers now (one per task at most), in the current company. */
public interface TaskTurnRunStore {

    /** Kept for its task, in place of any it had. */
    void save(TaskTurnRun run);

    Optional<TaskTurnRun> find(String taskId);

    Optional<TaskTurnRun> findByKey(String runKey);

    void delete(String taskId);
}
