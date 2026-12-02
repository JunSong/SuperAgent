package com.superagent.core.inbox;

import java.time.Instant;

/**
 * A to-do extracted from received messages. {@code eventIds} (comma-separated) point back at the
 * messages it came from, so a wrong extraction can be checked against the source.
 */
public record InboxTodo(
        String id,
        String owner,
        String title,
        String detail,
        String requester,
        String due,
        String eventIds,
        String source,
        TodoStatus status,
        String taskId,
        Instant createdAt,
        Instant updatedAt,
        /** The requirement it became: {@code <projectId>|<label>} (e.g. "p1|#12"), or null. */
        String requirement) {

    public InboxTodo(String id, String owner, String title, String detail, String requester, String due, String eventIds,
                     String source, TodoStatus status, String taskId, Instant createdAt, Instant updatedAt) {
        this(id, owner, title, detail, requester, due, eventIds, source, status, taskId, createdAt, updatedAt, null);
    }

    /** REQUIREMENT: it became a requirement of a project (see {@link #requirement}). */
    public enum TodoStatus { OPEN, TASKED, DONE, DISMISSED, REQUIREMENT }

    public InboxTodo withStatus(TodoStatus newStatus, String newTaskId) {
        return new InboxTodo(id, owner, title, detail, requester, due, eventIds, source, newStatus,
                newTaskId != null ? newTaskId : taskId, createdAt, Instant.now(), requirement);
    }

    public InboxTodo asRequirement(String projectId, String label) {
        return new InboxTodo(id, owner, title, detail, requester, due, eventIds, source, TodoStatus.REQUIREMENT, taskId,
                createdAt, Instant.now(), projectId + "|" + label);
    }
}
