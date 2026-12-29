package com.superagent.web.channel;

import com.superagent.api.ApiResponse;
import com.superagent.api.channel.ChannelSettingDto;
import com.superagent.api.channel.ChannelSettingsDto;
import com.superagent.event.channel.ChannelSettingsService;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** The Office suites page reads and saves per-channel pacing and alert thresholds. */
class ChannelSettingsControllerTest {

    private final ChannelSettingsService settings = mock(ChannelSettingsService.class);
    private final ChannelSettingsController controller = new ChannelSettingsController(settings);

    @Test
    void readsAndUpdatesThePerChannelSettings() {
        ChannelSettingsDto current = new ChannelSettingsDto(List.of(
                new ChannelSettingDto("feishu", 20, 30, 50, 10_000)));
        when(settings.get()).thenReturn(current);
        when(settings.update(current)).thenReturn(current);

        ApiResponse<ChannelSettingsDto> read = controller.get();
        ApiResponse<ChannelSettingsDto> written = controller.update(current);

        verify(settings).get();
        verify(settings).update(current);
        assertThat(read.code()).isEqualTo(ApiResponse.CODE_OK);
        assertThat(written.data()).isEqualTo(current);
    }
}
