package com.superagent.web.channel;

import com.superagent.api.ApiResponse;
import com.superagent.api.channel.ChannelOutboxDto;
import com.superagent.core.channel.ChannelOutboxMessage;
import com.superagent.core.channel.ChannelSendOrigin;
import com.superagent.event.channel.ChannelOutboxService;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** The Office suites page lists recent outbound messages and how each one was delivered. */
class ChannelOutboxControllerTest {

    private final ChannelOutboxService outbox = mock(ChannelOutboxService.class);
    private final ChannelOutboxController controller = new ChannelOutboxController(outbox);

    @Test
    void mapsRecentOutboundMessagesForTheAdminPage() {
        ChannelOutboxMessage message = ChannelOutboxMessage.pending("u1", "feishu", "hello",
                ChannelSendOrigin.SYSTEM, "k1");
        when(outbox.recent(50)).thenReturn(List.of(message));

        ApiResponse<List<ChannelOutboxDto>> response = controller.recent(50);

        verify(outbox).recent(50);
        assertThat(response.code()).isEqualTo(ApiResponse.CODE_OK);
        ChannelOutboxDto dto = response.data().get(0);
        assertThat(dto.id()).isEqualTo(message.id());
        assertThat(dto.owner()).isEqualTo("u1");
        assertThat(dto.channel()).isEqualTo("feishu");
        assertThat(dto.body()).isEqualTo("hello");
        assertThat(dto.status()).isEqualTo(ChannelOutboxMessage.PENDING);
        assertThat(dto.attempts()).isZero();
        assertThat(dto.origin()).isEqualTo(ChannelSendOrigin.SYSTEM.name());
    }
}
