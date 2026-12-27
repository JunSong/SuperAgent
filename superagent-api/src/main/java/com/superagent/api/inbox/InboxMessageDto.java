package com.superagent.api.inbox;

import java.time.Instant;

/** One received message as the audit page lists it. */
public record InboxMessageDto(
        String id,
        String owner,
        String channel,
        String chatName,
        String chatType,
        String senderName,
        String text,
        String projectId,
        Instant occurredAt,
        Instant receivedAt) {
}
