package com.superagent.api.inbox;

import java.time.Instant;

/** A to-do extracted from received messages; status is open | tasked | done | dismissed. */
public record InboxTodoDto(String id, String title, String detail, String requester, String due, String source,
                           String status, String taskId, Instant createdAt,
                           /** The requirement it became: project id and label (#12); null otherwise. */
                           String requirementProject, String requirement) {

    public InboxTodoDto(String id, String title, String detail, String requester, String due, String source,
                        String status, String taskId, Instant createdAt) {
        this(id, title, detail, requester, due, source, status, taskId, createdAt, null, null);
    }
}
