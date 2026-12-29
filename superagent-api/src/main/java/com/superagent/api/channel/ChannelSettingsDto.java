package com.superagent.api.channel;

import java.util.List;

/** Every configurable channel's outbound pacing and alert thresholds, in page order. */
public record ChannelSettingsDto(List<ChannelSettingDto> channels) {
}
