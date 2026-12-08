package com.superagent.core.task;

import java.util.Map;

/**
 * What a task's agent noted along the way and handed in (notes_submit): the material it gathered, its evidence log.
 * The platform's checks and reviewers read these, not files in the agent's workspace (v0.4 §3). One note per name.
 */
public interface TaskNoteStore {

    /** Sets the task's note of this name, replacing what it held. */
    void put(String taskId, String name, String content);

    /** The task's notes, name → content. */
    Map<String, String> notes(String taskId);
}
