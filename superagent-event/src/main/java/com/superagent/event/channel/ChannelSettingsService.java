package com.superagent.event.channel;

import com.superagent.api.channel.ChannelSettingDto;
import com.superagent.api.channel.ChannelSettingsDto;
import com.superagent.core.channel.ChannelSettings;
import com.superagent.core.settings.SystemSettingStore;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.Map;

/** Reads and saves per-channel outbound pacing and alert thresholds for the Office suites page. */
@Service
public class ChannelSettingsService {

    private final SystemSettingStore store;
    private int defaultPerMinute = ChannelSettings.DEFAULT_PER_MINUTE;

    public ChannelSettingsService(SystemSettingStore store) {
        this.store = store;
    }

    @Value("${superagent.channel.outbox.per-minute:20}")
    void setDefaultPerMinute(int perMinute) {
        this.defaultPerMinute = Math.max(0, perMinute);
    }

    public ChannelSettingsDto get() {
        Map<String, String> all = store.all();
        return new ChannelSettingsDto(ChannelSettings.CHANNELS.stream().map(channel -> {
            ChannelSettings.Limits limits = ChannelSettings.limits(all, channel, defaultPerMinute);
            return new ChannelSettingDto(channel, limits.perMinute(), limits.failureRate(), limits.backlog(),
                    limits.latencyMs());
        }).toList());
    }

    public ChannelSettingsDto update(ChannelSettingsDto request) {
        if (request == null || request.channels() == null) {
            throw new IllegalArgumentException("缺少渠道配置");
        }
        for (ChannelSettingDto entry : request.channels()) {
            validate(entry);
        }
        for (ChannelSettingDto entry : request.channels()) {
            store.put(ChannelSettings.key(entry.channel(), ChannelSettings.PER_MINUTE),
                    String.valueOf(entry.perMinute()));
            store.put(ChannelSettings.key(entry.channel(), ChannelSettings.FAILURE_RATE),
                    String.valueOf(entry.failureRate()));
            store.put(ChannelSettings.key(entry.channel(), ChannelSettings.BACKLOG),
                    String.valueOf(entry.backlog()));
            store.put(ChannelSettings.key(entry.channel(), ChannelSettings.LATENCY_MS),
                    String.valueOf(entry.latencyMs()));
        }
        return get();
    }

    private static void validate(ChannelSettingDto entry) {
        if (entry == null || entry.channel() == null || !ChannelSettings.CHANNELS.contains(entry.channel())) {
            throw new IllegalArgumentException("未知渠道：" + (entry == null ? "" : entry.channel()));
        }
        if (entry.perMinute() < 0 || entry.perMinute() > ChannelSettings.MAX_PER_MINUTE) {
            throw new IllegalArgumentException("每分钟发送上限要在 0 到 " + ChannelSettings.MAX_PER_MINUTE
                    + " 之间（0 表示不限流）");
        }
        if (entry.failureRate() < 0 || entry.failureRate() > 100) {
            throw new IllegalArgumentException("失败率阈值要在 0 到 100 之间（0 表示关闭）");
        }
        if (entry.backlog() < 0 || entry.backlog() > ChannelSettings.MAX_BACKLOG) {
            throw new IllegalArgumentException("积压阈值要在 0 到 " + ChannelSettings.MAX_BACKLOG + " 之间（0 表示关闭）");
        }
        if (entry.latencyMs() < 0 || entry.latencyMs() > ChannelSettings.MAX_LATENCY_MS) {
            throw new IllegalArgumentException("延迟阈值要在 0 到 " + ChannelSettings.MAX_LATENCY_MS
                    + " 毫秒之间（0 表示关闭）");
        }
    }
}
