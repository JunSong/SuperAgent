package com.superagent.web.channel;

import com.superagent.api.ApiPaths;
import com.superagent.api.ApiResponse;
import com.superagent.api.channel.ChannelOutboxDto;
import com.superagent.core.channel.ChannelOutboxMessage;
import com.superagent.event.channel.ChannelOutboxService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/** System Settings → Office suites: recent outbound messages and how each one was delivered. */
@RestController
public class ChannelOutboxController {

    private final ChannelOutboxService outbox;

    public ChannelOutboxController(ChannelOutboxService outbox) {
        this.outbox = outbox;
    }

    @GetMapping(ApiPaths.ADMIN_CHANNEL_OUTBOX)
    public ApiResponse<List<ChannelOutboxDto>> recent(@RequestParam(defaultValue = "50") int limit) {
        return ApiResponse.ok(outbox.recent(limit).stream().map(ChannelOutboxController::toDto).toList());
    }

    private static ChannelOutboxDto toDto(ChannelOutboxMessage m) {
        return new ChannelOutboxDto(m.id(), m.owner(), m.channel(), m.body(), m.origin().name(), m.format(),
                m.senderIdentity(), m.status(), m.attempts(), m.nextAt(), m.externalId(), m.error(), m.createdAt(),
                m.updatedAt());
    }
}
