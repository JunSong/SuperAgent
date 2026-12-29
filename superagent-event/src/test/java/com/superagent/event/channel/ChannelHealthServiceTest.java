package com.superagent.event.channel;

import com.superagent.core.channel.ChannelHealth;
import com.superagent.core.channel.ChannelSettings;
import com.superagent.core.inbox.EventSource;
import com.superagent.core.tenant.TenantContext;
import com.superagent.platform.integration.IntegrationService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Counters and status: what the inbox and outbox saw, merged with what the connector reports. */
class ChannelHealthServiceTest {

    private final IntegrationService integrations = mock(IntegrationService.class);
    private final ChannelHealthService health = new ChannelHealthService(integrations);

    @BeforeEach
    void inCompany() {
        TenantContext.set("acme");
    }

    @AfterEach
    void leaveCompany() {
        TenantContext.clear();
    }

    @Test
    void countersAndTheReportedStatusAreMerged() {
        when(integrations.status(EventSource.FEISHU)).thenReturn("connected");
        health.received(EventSource.FEISHU);
        health.received(EventSource.FEISHU);
        health.sent(EventSource.FEISHU);
        health.failed(EventSource.FEISHU);

        List<ChannelHealth> all = health.all();
        ChannelHealth feishu = all.stream().filter(h -> h.channel().equals(EventSource.FEISHU)).findFirst().orElseThrow();

        assertThat(feishu.status()).isEqualTo("connected");
        assertThat(feishu.inbound()).isEqualTo(2);
        assertThat(feishu.outbound()).isEqualTo(1);
        assertThat(feishu.failures()).isEqualTo(1);
        assertThat(feishu.lastReceivedAt()).isNotNull();
        assertThat(all).hasSize(ChannelSettings.CHANNELS.size());
    }

    @Test
    void weComIsAWebhookWithoutAConnectionToReport() {
        ChannelHealth wecom = health.all().stream()
                .filter(h -> h.channel().equals(EventSource.WECOM)).findFirst().orElseThrow();
        assertThat(wecom.status()).isEqualTo("webhook");

        health.verifyFailed(EventSource.WECOM);
        assertThat(health.all().stream().filter(h -> h.channel().equals(EventSource.WECOM)).findFirst()
                .orElseThrow().verifyFailures()).isEqualTo(1);
    }

    @Test
    void theLastSuccessfulSendLatencyIsKeptUntilAnotherSendReports() {
        health.sent(EventSource.FEISHU, 123);
        assertThat(feishu().lastSendMs()).isEqualTo(123);

        health.sent(EventSource.FEISHU);
        assertThat(feishu().lastSendMs()).isEqualTo(123);

        health.sent(EventSource.FEISHU, 0);
        assertThat(feishu().lastSendMs()).isZero();
    }

    private ChannelHealth feishu() {
        return health.all().stream().filter(h -> h.channel().equals(EventSource.FEISHU)).findFirst().orElseThrow();
    }
}
