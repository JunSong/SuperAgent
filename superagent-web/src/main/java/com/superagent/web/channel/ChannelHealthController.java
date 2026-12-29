package com.superagent.web.channel;

import com.superagent.api.ApiPaths;
import com.superagent.api.ApiResponse;
import com.superagent.api.channel.ChannelHealthDto;
import com.superagent.event.channel.ChannelHealthService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/** System Settings → Connections: how each messaging channel is doing, for administrators. */
@RestController
public class ChannelHealthController {

    private final ChannelHealthService health;

    public ChannelHealthController(ChannelHealthService health) {
        this.health = health;
    }

    @GetMapping(ApiPaths.ADMIN_CHANNEL_HEALTH)
    public ApiResponse<List<ChannelHealthDto>> all() {
        return ApiResponse.ok(health.all().stream().map(h -> new ChannelHealthDto(h.channel(), h.status(),
                h.lastError(), h.lastConnectedAt(), h.lastReceivedAt(), h.inbound(), h.outbound(), h.failures(),
                h.verifyFailures(), h.lastSendMs())).toList());
    }
}
