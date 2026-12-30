package com.superagent.core.project;

import java.time.Instant;
import java.util.List;

/**
 * One instruction in a project's command queue (docs/superagent-project.html §9): from a channel other than the
 * project chat (a bound group message, a requirement change, a task result, an API call). The project SuperAgent
 * reads pending ones in its background round and marks them handled once folded into tasks or notes; {@code taskIds}
 * are the tasks that round created for it.
 */
public record ProjectCommand(String id, String projectId, String source, String sender, String content, String status,
                             String externalKey, Instant createdAt, Instant handledAt, List<String> taskIds) {

    public static final String STATUS_PENDING = "pending";
    public static final String STATUS_HANDLED = "handled";

    public static final String SOURCE_CHANNEL = "channel";
    public static final String SOURCE_REQUIREMENT = "requirement";
    public static final String SOURCE_TASK = "task";
    public static final String SOURCE_HUMAN = "human";
    public static final String SOURCE_API = "api";

    public ProjectCommand {
        taskIds = taskIds == null ? List.of() : List.copyOf(taskIds);
    }

    /** The shape before a handled command kept the tasks made for it. */
    public ProjectCommand(String id, String projectId, String source, String sender, String content, String status,
                          String externalKey, Instant createdAt, Instant handledAt) {
        this(id, projectId, source, sender, content, status, externalKey, createdAt, handledAt, List.of());
    }

    public ProjectCommand handled(Instant at, List<String> tasks) {
        return new ProjectCommand(id, projectId, source, sender, content, STATUS_HANDLED, externalKey, createdAt, at,
                tasks);
    }

    public boolean pending() {
        return STATUS_PENDING.equals(status);
    }
}
