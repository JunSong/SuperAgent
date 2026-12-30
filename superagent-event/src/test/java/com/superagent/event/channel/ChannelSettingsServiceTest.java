package com.superagent.event.channel;

import com.superagent.api.channel.ChannelSettingDto;
import com.superagent.api.channel.ChannelSettingsDto;
import com.superagent.core.channel.ChannelSettings;
import com.superagent.core.settings.SystemSettingStore;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Per-channel pacing and alert thresholds: defaults, saved overrides and validation. */
class ChannelSettingsServiceTest {

    private final Map<String, String> values = new LinkedHashMap<>();
    private final SystemSettingStore store = new SystemSettingStore() {
        @Override public Map<String, String> all() {
            return values;
        }

        @Override public void put(String key, String value) {
            values.put(key, value);
        }
    };
    private final ChannelSettingsService service = new ChannelSettingsService(store);

    @Test
    void returnsDefaultsWhenNothingWasSaved() {
        service.setDefaultPerMinute(7);

        ChannelSettingsDto settings = service.get();

        assertThat(settings.channels()).extracting(ChannelSettingDto::channel)
                .containsExactlyElementsOf(ChannelSettings.CHANNELS);
        ChannelSettingDto feishu = settings.channels().get(0);
        assertThat(feishu.perMinute()).isEqualTo(7);
        assertThat(feishu.failureRate()).isEqualTo(ChannelSettings.DEFAULT_FAILURE_RATE);
        assertThat(feishu.backlog()).isEqualTo(ChannelSettings.DEFAULT_BACKLOG);
        assertThat(feishu.latencyMs()).isEqualTo(ChannelSettings.DEFAULT_LATENCY_MS);
    }

    @Test
    void savesAndReadsBackPerChannelValues() {
        ChannelSettingsDto saved = service.update(new ChannelSettingsDto(List.of(
                new ChannelSettingDto("feishu", 5, 40, 10, 2000),
                new ChannelSettingDto("wecom", 0, 0, 0, 0))));

        ChannelSettingDto feishu = saved.channels().stream()
                .filter(c -> c.channel().equals("feishu")).findFirst().orElseThrow();
        assertThat(feishu).isEqualTo(new ChannelSettingDto("feishu", 5, 40, 10, 2000));
        ChannelSettingDto wecom = saved.channels().stream()
                .filter(c -> c.channel().equals("wecom")).findFirst().orElseThrow();
        assertThat(wecom).isEqualTo(new ChannelSettingDto("wecom", 0, 0, 0, 0));
        assertThat(values).containsEntry(ChannelSettings.key("feishu", ChannelSettings.PER_MINUTE), "5")
                .containsEntry(ChannelSettings.key("wecom", ChannelSettings.FAILURE_RATE), "0");
    }

    @Test
    void rejectsUnknownChannelsAndOutOfRangeValuesWithoutSavingAnything() {
        assertThatThrownBy(() -> service.update(new ChannelSettingsDto(List.of(
                new ChannelSettingDto("unknown", 1, 1, 1, 1)))))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("未知渠道");
        assertThatThrownBy(() -> service.update(new ChannelSettingsDto(List.of(
                new ChannelSettingDto("feishu", 5, 40, 10, 2000),
                new ChannelSettingDto("dingtalk", 1, 101, 1, 1)))))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("失败率阈值");
        assertThat(values).isEmpty();
    }
}
