package com.superagent.gateway;

import com.sun.net.httpserver.HttpServer;
import com.superagent.core.chat.RunCredential;
import com.superagent.core.gateway.ModelRunLease;
import com.superagent.core.tenant.TenantContext;
import com.superagent.platform.provider.CredentialService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Review regressions: C3 header allow-list, body passed through, C6 revoke TOCTOU. */
class UpstreamProxyReviewFixesTest {

    private HttpServer stub;
    private final AtomicInteger stubHits = new AtomicInteger();
    private final AtomicReference<String> seenCookie = new AtomicReference<>();
    private final AtomicReference<String> seenBody = new AtomicReference<>();
    private final AtomicReference<java.util.List<String>> seenAnthropicVersions = new AtomicReference<>();
    private String stubBase;

    @BeforeEach
    void startStub() throws IOException {
        stub = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        stub.createContext("/anthropic/v1/messages", exchange -> {
            stubHits.incrementAndGet();
            seenCookie.set(exchange.getRequestHeaders().getFirst("Cookie"));
            seenAnthropicVersions.set(exchange.getRequestHeaders().get("anthropic-version"));
            seenBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] body = "ok".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        stub.start();
        stubBase = "http://127.0.0.1:" + stub.getAddress().getPort() + "/anthropic";
    }

    @AfterEach
    void stop() {
        stub.stop(0);
    }

    @Test
    void stripsCookieAndForwardsBodyAsIs() throws Exception {
        Clock clock = Clock.fixed(Instant.parse("2026-11-15T12:00:00Z"), ZoneOffset.UTC);
        CredentialService credentials = mock(CredentialService.class);
        when(credentials.current(eq("deepseek")))
                .thenReturn(new CredentialService.Choice(new RunCredential("k1", stubBase, "sk", false)));
        ModelRunGrants grants = new ModelRunGrants(Set.of("deepseek"), "http://cp", clock);
        UpstreamProxy proxy = new UpstreamProxy(credentials, HttpClient.newHttpClient(), clock);

        ModelRunLease lease = TenantContext.call("co1",
                () -> grants.issue("t", "r", "alice", "deepseek", "deepseek-chat", Duration.ofMinutes(5)));
        byte[] body = "{\"model\":\"deepseek-chat\",\"max_tokens\":256000}".getBytes(StandardCharsets.UTF_8);
        int status = proxy.forward(grants.require("Bearer " + lease.token()), "anthropic", "/v1/messages",
                "POST", Map.of("Cookie", "JSESSIONID=secret", "Content-Type", "application/json"),
                body, new ByteArrayOutputStream(), (c, ct) -> {
                });
        assertThat(status).isEqualTo(200);
        assertThat(stubHits.get()).isEqualTo(1);
        assertThat(seenCookie.get()).isNull();
        assertThat(seenBody.get()).isEqualTo(new String(body, StandardCharsets.UTF_8));
    }

    @Test
    void anthropicVersionIsSetOnceEvenWhenCliSendsIt() throws Exception {
        Clock clock = Clock.fixed(Instant.parse("2026-11-15T12:00:00Z"), ZoneOffset.UTC);
        CredentialService credentials = mock(CredentialService.class);
        when(credentials.current(eq("deepseek")))
                .thenReturn(new CredentialService.Choice(new RunCredential("k1", stubBase, "sk", false)));
        ModelRunGrants grants = new ModelRunGrants(Set.of("deepseek"), "http://cp", clock);
        UpstreamProxy proxy = new UpstreamProxy(credentials, HttpClient.newHttpClient(), clock);

        ModelRunLease lease = TenantContext.call("co1",
                () -> grants.issue("t", "r", "alice", "deepseek", "deepseek-chat", Duration.ofMinutes(5)));
        byte[] body = "{\"model\":\"deepseek-chat\",\"max_tokens\":8}".getBytes(StandardCharsets.UTF_8);
        int status = proxy.forward(grants.require("Bearer " + lease.token()), "anthropic", "/v1/messages",
                "POST", Map.of("anthropic-version", "2023-06-01", "Content-Type", "application/json"),
                body, new ByteArrayOutputStream(), (c, ct) -> {
                });
        assertThat(status).isEqualTo(200);
        assertThat(seenAnthropicVersions.get()).containsExactly("2023-06-01");
    }

    @Test
    void revokeDuringForwardBlocksOutbound() throws Exception {
        Clock clock = Clock.fixed(Instant.parse("2026-11-15T12:00:00Z"), ZoneOffset.UTC);
        CredentialService credentials = mock(CredentialService.class);
        when(credentials.current(eq("deepseek")))
                .thenReturn(new CredentialService.Choice(new RunCredential("k1", stubBase, "sk", false)));
        ModelRunGrants grants = new ModelRunGrants(Set.of("deepseek"), "http://cp", clock);
        UpstreamProxy proxy = new UpstreamProxy(credentials, HttpClient.newHttpClient(), clock);
        proxy.setGrants(grants);

        ModelRunLease lease = TenantContext.call("co1",
                () -> grants.issue("t", "r", "alice", "deepseek", "deepseek-chat", Duration.ofMinutes(5)));
        ModelRunGrant snapshot = grants.require("Bearer " + lease.token());
        grants.revoke(lease.token());
        assertThatThrownBy(() -> proxy.forward(snapshot, "anthropic", "/v1/messages", "POST", Map.of(),
                "{\"model\":\"deepseek-chat\"}".getBytes(StandardCharsets.UTF_8),
                new ByteArrayOutputStream(), (c, ct) -> {
                }))
                .isInstanceOf(ModelRunGrants.UnauthorizedGatewayException.class);
        assertThat(stubHits.get()).isZero();
    }
}
