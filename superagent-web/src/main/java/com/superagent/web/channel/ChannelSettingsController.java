package com.superagent.web.channel;

import com.superagent.api.ApiPaths;
import com.superagent.api.ApiResponse;
import com.superagent.api.channel.ChannelSettingsDto;
import com.superagent.event.channel.ChannelSettingsService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** System Settings → Office suites: per-channel outbound pacing and alert thresholds. */
@RestController
public class ChannelSettingsController {

    private final ChannelSettingsService settings;

    public ChannelSettingsController(ChannelSettingsService settings) {
        this.settings = settings;
    }

    @GetMapping(ApiPaths.ADMIN_CHANNEL_SETTINGS)
    public ApiResponse<ChannelSettingsDto> get() {
        return ApiResponse.ok(settings.get());
    }

    @PutMapping(ApiPaths.ADMIN_CHANNEL_SETTINGS)
    public ApiResponse<ChannelSettingsDto> update(@RequestBody ChannelSettingsDto request) {
        return ApiResponse.ok(settings.update(request));
    }
}
