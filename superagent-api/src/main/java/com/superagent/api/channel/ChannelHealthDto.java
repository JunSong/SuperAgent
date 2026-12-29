package com.superagent.api.channel;

import java.time.Instant;

/** One channel's health for the administration page. */
public record ChannelHealthDto(
        String channel,
        String status,
        String lastError,
        Instant lastConnectedAt,
        Instant lastReceivedAt,
        long inbound,
        long outbound,
        long failures,
        long verifyFailures,
        long lastSendMs) {
}
