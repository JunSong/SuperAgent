package com.superagent.core.notify;

import java.time.Instant;
import java.util.UUID;

/**
 * One attempt to tell a person something, through one channel: kept so administrators can see what went out, where,
 * and what failed — and so a channel that is down can be retried without sending the same notice twice.
 */
public record NotificationLog(String id, String owner, String channel, String body, String status, String error,
                              Instant createdAt, Instant sentAt) {

    public static final String PENDING = "pending";
    public static final String SENT = "sent";
    public static final String FAILED = "failed";

    public static NotificationLog pending(String owner, String channel, String body) {
        return new NotificationLog(UUID.randomUUID().toString(), owner, channel, body, PENDING, null, Instant.now(), null);
    }

    public NotificationLog sent() {
        return new NotificationLog(id, owner, channel, body, SENT, null, createdAt, Instant.now());
    }

    public NotificationLog failed(String why) {
        String error = why == null ? "" : why.length() > 990 ? why.substring(0, 990) : why;
        return new NotificationLog(id, owner, channel, body, FAILED, error, createdAt, null);
    }
}
