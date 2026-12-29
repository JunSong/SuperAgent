package com.superagent.api.channel;

/** One channel's outbound pacing and alert thresholds; 0 turns that limit or alert off. */
public record ChannelSettingDto(String channel, int perMinute, int failureRate, int backlog, long latencyMs) {
}
