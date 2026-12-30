package com.superagent.api.channel;

import java.time.Instant;

/** One queued or finished outbound channel message, as shown to administrators. */
public record ChannelOutboxDto(
        String id,
        String owner,
        String channel,
        String body,
        String origin,
        String format,
        String senderIdentity,
        String status,
        int attempts,
        Instant nextAt,
        String externalId,
        String error,
        Instant createdAt,
        Instant updatedAt) {
}
