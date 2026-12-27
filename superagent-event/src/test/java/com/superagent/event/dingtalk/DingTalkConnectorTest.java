package com.superagent.event.dingtalk;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.superagent.core.tenant.TenantContext;
import com.superagent.platform.integration.IntegrationService;
import org.junit.jupiter.api.Test;

import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * DingTalk Stream frames: every one is acknowledged with its message id, pings echo their data, text is read out.
 * Each company has its own connection and status.
 */
class DingTalkConnectorTest {

    private final ObjectMapper json = new ObjectMapper();

    private static final class FakeSocket implements WebSocket {
        final List<String> sent = new ArrayList<>();
        boolean aborted;
        @Override public CompletableFuture<WebSocket> sendText(CharSequence data, boolean last) { sent.add(data.toString()); return CompletableFuture.completedFuture(this); }
        @Override public CompletableFuture<WebSocket> sendBinary(ByteBuffer data, boolean last) { return CompletableFuture.completedFuture(this); }
        @Override public CompletableFuture<WebSocket> sendPing(ByteBuffer message) { return CompletableFuture.completedFuture(this); }
        @Override public CompletableFuture<WebSocket> sendPong(ByteBuffer message) { return CompletableFuture.completedFuture(this); }
        @Override public CompletableFuture<WebSocket> sendClose(int statusCode, String reason) { return CompletableFuture.completedFuture(this); }
        @Override public void request(long n) { }
        @Override public String getSubprotocol() { return ""; }
        @Override public boolean isOutputClosed() { return false; }
        @Override public boolean isInputClosed() { return false; }
        @Override public void abort() { aborted = true; }
    }

    private DingTalkConnector connector() {
        return new DingTalkConnector(mock(com.superagent.platform.integration.IntegrationService.class),
                new com.superagent.platform.integration.ChannelModeService(
                        mock(com.superagent.core.settings.SystemSettingStore.class), event -> { }),
                mock(com.superagent.core.inbox.EventSourceStore.class),
                new com.superagent.event.channel.ChannelIdentityService(mock(com.superagent.core.inbox.EventSourceStore.class)),
                mock(com.superagent.core.user.UserStore.class),
                mock(com.superagent.event.InboxService.class),
                mock(com.superagent.event.channel.ChannelMediaService.class),
                new com.superagent.event.channel.ChannelAddressing(
                        mock(com.superagent.event.channel.ChannelChatBindingService.class)),
                "http://127.0.0.1:1", "http://127.0.0.1:1");
    }

    @Test
    void framesAreAcknowledgedAndPingsEchoed() throws Exception {
        DingTalkConnector c = connector();
        FakeSocket ws = new FakeSocket();
        DingTalkConnector.Connection conn = c.new Connection("acme", "ding-app", "s");
        c.handleFrame(conn, ws, "{\"type\":\"SYSTEM\",\"headers\":{\"topic\":\"ping\",\"messageId\":\"p1\"},\"data\":\"{\\\"opaque\\\":1}\"}");
        c.handleFrame(conn, ws, "{\"type\":\"CALLBACK\",\"headers\":{\"topic\":\"" + DingTalkConnector.BOT_TOPIC
                + "\",\"messageId\":\"m1\"},\"data\":\"{}\"}");
        assertThat(ws.sent).hasSize(2);
        JsonNode ping = json.readTree(ws.sent.get(0));
        assertThat(ping.path("code").asInt()).isEqualTo(200);
        assertThat(ping.path("headers").path("messageId").asText()).isEqualTo("p1");
        assertThat(ping.path("data").asText()).isEqualTo("{\"opaque\":1}");
        assertThat(json.readTree(ws.sent.get(1)).path("headers").path("messageId").asText()).isEqualTo("m1");

        c.handleFrame(conn, ws, "{\"type\":\"SYSTEM\",\"headers\":{\"topic\":\"disconnect\",\"messageId\":\"d1\"}}");
        assertThat(ws.aborted).isTrue();
        c.stop();
    }

    @Test
    void eachCompanyHasItsOwnConnectionAndStatus() {
        IntegrationService integrations = mock(IntegrationService.class);
        when(integrations.ready(IntegrationService.DINGTALK)).thenReturn(true);
        when(integrations.value(IntegrationService.DINGTALK, "clientId"))
                .thenAnswer(i -> Optional.of("app-" + TenantContext.require()));
        when(integrations.value(IntegrationService.DINGTALK, "clientSecret")).thenReturn(Optional.of("s"));
        List<String> reported = new CopyOnWriteArrayList<>();
        doAnswer(i -> reported.add(TenantContext.require() + ":" + i.getArgument(1)))
                .when(integrations).setStatus(eq(IntegrationService.DINGTALK), anyString(), any());
        DingTalkConnector c = new DingTalkConnector(integrations,
                new com.superagent.platform.integration.ChannelModeService(
                        mock(com.superagent.core.settings.SystemSettingStore.class), event -> { }),
                mock(com.superagent.core.inbox.EventSourceStore.class),
                new com.superagent.event.channel.ChannelIdentityService(mock(com.superagent.core.inbox.EventSourceStore.class)),
                mock(com.superagent.core.user.UserStore.class), mock(com.superagent.event.InboxService.class),
                mock(com.superagent.event.channel.ChannelMediaService.class),
                new com.superagent.event.channel.ChannelAddressing(
                        mock(com.superagent.event.channel.ChannelChatBindingService.class)),
                "http://127.0.0.1:1", "http://127.0.0.1:1");

        TenantContext.run("acme", c::reconnect);
        TenantContext.run("globex", c::reconnect);
        DingTalkConnector.Connection globex = TenantContext.call("globex", c::connection);
        TenantContext.run("acme", c::reconnect); // acme changed its app: globex's connection is untouched

        assertThat(TenantContext.call("acme", c::connection).clientId).isEqualTo("app-acme");
        assertThat(TenantContext.call("globex", c::connection)).isSameAs(globex);
        assertThat(globex.clientId).isEqualTo("app-globex");
        assertThat(globex.closed).isFalse();
        assertThat(reported).contains("acme:error", "globex:error"); // nothing listens on port 1

        c.stop();
        assertThat(globex.closed).isTrue();
        assertThat(TenantContext.call("acme", c::connection)).isNull();
    }

    @Test
    void readsTheTextOfEachKindOfMessage() throws Exception {
        assertThat(DingTalkConnector.text(json.readTree("{\"msgtype\":\"text\",\"text\":{\"content\":\"  周报写好了吗 \"}}")))
                .isEqualTo("周报写好了吗");
        assertThat(DingTalkConnector.text(json.readTree(
                "{\"msgtype\":\"richText\",\"content\":{\"richText\":[{\"text\":\"看下\"},{\"downloadCode\":\"x\"},{\"text\":\"这个\"}]}}")))
                .isEqualTo("看下这个");
        assertThat(DingTalkConnector.text(json.readTree("{\"msgtype\":\"file\",\"content\":{\"fileName\":\"方案.pdf\"}}")))
                .isEqualTo("[文件] 方案.pdf");
        assertThat(DingTalkConnector.mobile("+86 138-0013-8000")).isEqualTo("13800138000");
    }
}
