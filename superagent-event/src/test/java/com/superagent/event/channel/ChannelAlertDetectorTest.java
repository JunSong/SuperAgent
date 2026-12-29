package com.superagent.event.channel;

import com.superagent.core.channel.ChannelHealth;
import com.superagent.core.channel.ChannelOutboxStore;
import com.superagent.core.notify.NotificationMessage;
import com.superagent.core.notify.NotificationPublisher;
import com.superagent.core.notify.NotificationSeverity;
import com.superagent.core.settings.SystemSettingStore;
import com.superagent.core.tenant.TenantContext;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ChannelAlertDetectorTest {

    private final ChannelHealthService health = mock(ChannelHealthService.class);
    private final NotificationPublisher publisher = mock(NotificationPublisher.class);
    private final ChannelAlertDetector detector = new ChannelAlertDetector(health, null, null);

    @Test
    void anErroredConnectionAndSendsThatAllFailRaiseAlerts() {
        when(health.all()).thenReturn(List.of(h("feishu", "error", 10, 2)), List.of(h("feishu", "error", 10, 6)));

        TenantContext.run("acme", () -> detector.check(publisher));
        TenantContext.run("acme", () -> detector.check(publisher));

        ArgumentCaptor<NotificationMessage> sent = ArgumentCaptor.forClass(NotificationMessage.class);
        verify(publisher, times(3)).publish(sent.capture());
        assertThat(sent.getAllValues()).extracting(NotificationMessage::fingerprint)
                .containsExactly("channel:feishu:down", "channel:feishu:down", "channel:feishu:send");
    }

    @Test
    void aConnectedChannelThatSendsAgainIsResolved() {
        when(health.all()).thenReturn(List.of(h("feishu", "connected", 10, 6)), List.of(h("feishu", "connected", 12, 6)));

        TenantContext.run("acme", () -> detector.check(publisher));
        TenantContext.run("acme", () -> detector.check(publisher));

        verify(publisher, times(2)).resolve(eq("channel:feishu:down"), anyString());
        verify(publisher).resolve(eq("channel:feishu:send"), anyString());
    }

    @Test
    void failureRateThresholdIsConfigurable() {
        ChannelAlertDetector detector = new ChannelAlertDetector(health, null, null);
        SystemSettingStore settings = mock(SystemSettingStore.class);
        when(settings.all()).thenReturn(Map.of("channel.feishu.failure-rate", "80"));
        detector.setSettings(settings);
        when(health.all()).thenReturn(List.of(h("feishu", "connected", 10, 2)),
                List.of(h("feishu", "connected", 12, 6)));

        TenantContext.run("acme", () -> detector.check(publisher));
        TenantContext.run("acme", () -> detector.check(publisher));

        verify(publisher, never()).publish(argThat(m -> "channel:feishu:send".equals(m.fingerprint())));
        verify(publisher).resolve(eq("channel:feishu:send"), anyString());
    }

    @Test
    void aHighFailureRateRaisesTheSendAlert() {
        ChannelAlertDetector detector = new ChannelAlertDetector(health, null, null);
        when(health.all()).thenReturn(List.of(h("feishu", "connected", 10, 2)),
                List.of(h("feishu", "connected", 12, 6)));

        TenantContext.run("acme", () -> detector.check(publisher));
        TenantContext.run("acme", () -> detector.check(publisher));

        ArgumentCaptor<NotificationMessage> sent = ArgumentCaptor.forClass(NotificationMessage.class);
        verify(publisher).publish(sent.capture());
        assertThat(sent.getValue().fingerprint()).isEqualTo("channel:feishu:send");
        assertThat(sent.getValue().severity()).isEqualTo(NotificationSeverity.MAJOR);
        assertThat(sent.getValue().body()).contains("失败率").contains("67%");
    }

    @Test
    void aBacklogAboveTheThresholdRaisesAndRecovers() {
        ChannelAlertDetector detector = new ChannelAlertDetector(health, null, null);
        ChannelOutboxService outbox = mock(ChannelOutboxService.class);
        SystemSettingStore settings = mock(SystemSettingStore.class);
        when(settings.all()).thenReturn(Map.of("channel.feishu.backlog", "5"));
        detector.setOutbox(outbox);
        detector.setSettings(settings);
        when(health.all()).thenReturn(List.of(h("feishu", "connected", 1, 0)));
        when(outbox.backlog("feishu")).thenReturn(new ChannelOutboxStore.Backlog(6, Instant.now()),
                new ChannelOutboxStore.Backlog(2, null));

        TenantContext.run("acme", () -> detector.check(publisher));
        verify(publisher).publish(argThat(m -> "channel:feishu:backlog".equals(m.fingerprint())));

        TenantContext.run("acme", () -> detector.check(publisher));
        verify(publisher).resolve(eq("channel:feishu:backlog"), anyString());
    }

    @Test
    void aSlowLastSendRaisesAndRecovers() {
        ChannelAlertDetector detector = new ChannelAlertDetector(health, null, null);
        SystemSettingStore settings = mock(SystemSettingStore.class);
        when(settings.all()).thenReturn(Map.of("channel.feishu.latency-ms", "1000"));
        detector.setSettings(settings);
        when(health.all()).thenReturn(List.of(h("feishu", "connected", 10, 2, 1500)),
                List.of(h("feishu", "connected", 10, 2, 200)));

        TenantContext.run("acme", () -> detector.check(publisher));
        verify(publisher).publish(argThat(m -> "channel:feishu:latency".equals(m.fingerprint())));

        TenantContext.run("acme", () -> detector.check(publisher));
        verify(publisher).resolve(eq("channel:feishu:latency"), anyString());
    }

    private static ChannelHealth h(String channel, String status, long outbound, long failures) {
        return h(channel, status, outbound, failures, 0);
    }

    private static ChannelHealth h(String channel, String status, long outbound, long failures, long lastSendMs) {
        return new ChannelHealth(channel, status, "app secret wrong", null, null, 0, outbound, failures, 0, lastSendMs,
                Instant.now());
    }
}
