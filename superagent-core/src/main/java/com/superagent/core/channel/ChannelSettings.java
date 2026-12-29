package com.superagent.core.channel;

import com.superagent.core.inbox.EventSource;

import java.util.List;
import java.util.Map;

/**
 * Per-channel outbound pacing and alert thresholds, set by an administrator. A zero limit or threshold turns that
 * control off; a missing or invalid saved value falls back to the default.
 */
public final class ChannelSettings {

    /** Channels the configuration page offers; each has a name in the UI and an outbox sender. */
    public static final List<String> CHANNELS = List.of(EventSource.FEISHU, EventSource.DINGTALK, EventSource.WECOM,
            EventSource.WECHAT_MP, EventSource.QQ_BOT, EventSource.SLACK);

    public static final String PER_MINUTE = "per-minute";
    public static final String FAILURE_RATE = "failure-rate";
    public static final String BACKLOG = "backlog";
    public static final String LATENCY_MS = "latency-ms";

    public static final int DEFAULT_PER_MINUTE = 20;
    public static final int DEFAULT_FAILURE_RATE = 30;
    public static final int DEFAULT_BACKLOG = 50;
    public static final long DEFAULT_LATENCY_MS = 10_000;
    /** A failure-rate alert needs at least this many failed sends, so one early failure is not a rate. */
    public static final int MIN_FAILURES = 3;
    public static final int MAX_PER_MINUTE = 1000;
    public static final int MAX_BACKLOG = 100_000;
    public static final long MAX_LATENCY_MS = 600_000;

    /** Effective limits for one channel. */
    public record Limits(int perMinute, int failureRate, int backlog, long latencyMs) {
    }

    private ChannelSettings() {
    }

    public static String key(String channel, String field) {
        return "channel." + channel + "." + field;
    }

    /** The channel's saved limits, with {@code defaultPerMinute} when its rate was never set. */
    public static Limits limits(Map<String, String> all, String channel, int defaultPerMinute) {
        int fallback = Math.max(0, defaultPerMinute);
        return new Limits(
                (int) number(all, key(channel, PER_MINUTE), fallback, 0, MAX_PER_MINUTE),
                (int) number(all, key(channel, FAILURE_RATE), DEFAULT_FAILURE_RATE, 0, 100),
                (int) number(all, key(channel, BACKLOG), DEFAULT_BACKLOG, 0, MAX_BACKLOG),
                number(all, key(channel, LATENCY_MS), DEFAULT_LATENCY_MS, 0, MAX_LATENCY_MS));
    }

    private static long number(Map<String, String> all, String key, long fallback, long min, long max) {
        String raw = all == null ? null : all.get(key);
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        try {
            long value = Long.parseLong(raw.strip());
            return value >= min && value <= max ? value : fallback;
        } catch (NumberFormatException e) {
            return fallback;
        }
    }
}
