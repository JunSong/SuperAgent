package com.superagent.event.channel;

import com.superagent.core.channel.ChannelHealth;
import com.superagent.core.channel.ChannelSettings;
import com.superagent.core.inbox.EventSource;
import com.superagent.core.tenant.TenantContext;
import com.superagent.platform.integration.IntegrationService;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * What each channel is doing: connection state from the connector, and counters from the inbox and the outbox.
 * Kept in memory; the numbers are rates and recency, not an audit trail.
 */
@Service
public class ChannelHealthService {

    static final class Counters {
        final AtomicLong inbound = new AtomicLong();
        final AtomicLong outbound = new AtomicLong();
        final AtomicLong failures = new AtomicLong();
        final AtomicLong verifyFailures = new AtomicLong();
        volatile long lastSendMs;
        volatile Instant lastConnectedAt;
        volatile Instant lastReceivedAt;
        volatile Instant updatedAt = Instant.now();
    }

    private final IntegrationService integrations;
    private final Map<String, Counters> counters = new ConcurrentHashMap<>();

    public ChannelHealthService(IntegrationService integrations) {
        this.integrations = integrations;
    }

    public void received(String channel) {
        Counters c = countersFor(channel);
        c.inbound.incrementAndGet();
        c.lastReceivedAt = Instant.now();
        touch(c);
    }

    public void sent(String channel) {
        sent(channel, -1);
    }

    /** One successful send, with how long it took; a negative latency keeps the previous reading. */
    public void sent(String channel, long latencyMs) {
        Counters c = countersFor(channel);
        c.outbound.incrementAndGet();
        if (latencyMs >= 0) {
            c.lastSendMs = latencyMs;
        }
        touch(c);
    }

    public void failed(String channel) {
        Counters c = countersFor(channel);
        c.failures.incrementAndGet();
        touch(c);
    }

    public void verifyFailed(String channel) {
        Counters c = countersFor(channel);
        c.verifyFailures.incrementAndGet();
        touch(c);
    }

    public void connected(String channel) {
        Counters c = countersFor(channel);
        c.lastConnectedAt = Instant.now();
        touch(c);
    }

    /** Every channel the platform knows, in a stable order. */
    public List<ChannelHealth> all() {
        return ChannelSettings.CHANNELS.stream()
                .map(this::healthOf)
                .toList();
    }

    private ChannelHealth healthOf(String channel) {
        Counters c = counters.get(key(channel));
        String reported = integrations.status(channel);
        String status = reported != null ? reported
                : EventSource.WECOM.equals(channel) ? "webhook" : null;
        return new ChannelHealth(channel, status, integrations.lastError(channel),
                c == null ? null : c.lastConnectedAt, c == null ? null : c.lastReceivedAt,
                c == null ? 0 : c.inbound.get(), c == null ? 0 : c.outbound.get(),
                c == null ? 0 : c.failures.get(), c == null ? 0 : c.verifyFailures.get(),
                c == null ? 0 : c.lastSendMs,
                c == null ? Instant.EPOCH : c.updatedAt);
    }

    private Counters countersFor(String channel) {
        return counters.computeIfAbsent(key(channel), k -> new Counters());
    }

    private static void touch(Counters c) {
        c.updatedAt = Instant.now();
    }

    private static String key(String channel) {
        return TenantContext.current().orElse("") + "/" + channel;
    }
}
