package com.superagent.gateway;

import com.superagent.core.chat.RunCredential;
import com.superagent.core.gateway.GatewayLimits;
import com.superagent.core.gateway.ModelRunLease;
import com.superagent.core.gateway.RunAttribution;
import com.superagent.core.tenant.TenantContext;
import com.superagent.core.usage.UsageContext;
import com.superagent.core.usage.UsageRecorder;
import com.superagent.platform.provider.CredentialService;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Small system calls ({@code ModelApi}) go through the control plane's own loopback gateway: a run token bound to the
 * control plane, the company key stays out of the call, and the call is metered with its attribution.
 */
class SmallCallRoutingTest {

    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-18T00:00:00Z"), ZoneOffset.UTC);

    private HttpServer vendor;
    private final List<String> seen = new CopyOnWriteArrayList<>();
    private final CredentialService credentials = mock(CredentialService.class);
    private final UsageRecorder recorder = mock(UsageRecorder.class);
    private final ModelRunGrants grants = new ModelRunGrants(CLOCK);
    private ControlModelGateway gateway;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void start() throws IOException {
        vendor = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        vendor.createContext("/v1/messages", x -> {
            seen.add("key=" + x.getRequestHeaders().getFirst("x-api-key") + " body="
                    + new String(x.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] json = ("{\"content\":[{\"type\":\"text\",\"text\":\"yes\"}],\"usage\":{\"input_tokens\":12,"
                    + "\"cache_read_input_tokens\":30,\"cache_creation_input_tokens\":4,\"output_tokens\":5}}")
                    .getBytes(StandardCharsets.UTF_8);
            x.getResponseHeaders().set("Content-Type", "application/json");
            x.sendResponseHeaders(200, json.length);
            try (OutputStream out = x.getResponseBody()) {
                out.write(json);
            }
        });
        vendor.start();
        when(credentials.current("claude", "claude-sonnet-4")).thenReturn(new CredentialService.Choice(
                new RunCredential("k1", "http://127.0.0.1:" + vendor.getAddress().getPort(), "sk-company", false)));

        ObjectProvider<UsageRecorder> usageProvider = mock(ObjectProvider.class);
        when(usageProvider.getIfAvailable()).thenReturn(recorder);
        GatewayLimiter limiter = new GatewayLimiter(() -> GatewayLimits.UNLIMITED, CLOCK);
        WorkerKeys keys = new WorkerKeys(grants, credentials, new GatewayShadowUsage(usageProvider), limiter, CLOCK);
        gateway = new ControlModelGateway(keys);
        ObjectProvider<ControlModelGateway> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(gateway);
        grants.setControlGateway(provider);
    }

    @AfterEach
    void stop() {
        gateway.stop();
        vendor.stop(0);
    }

    @Test
    void aSmallCallGetsAControlPlaneRunTokenAndTheKeyStaysInTheGateway() throws Exception {
        ModelRunLease lease = TenantContext.call("acme", () -> grants.issueLocal("turn-1", "run-1", "alice", "claude",
                "claude-sonnet-4", Duration.ofMinutes(5),
                RunAttribution.of("agent-1", "task-1", "sess-1", "msg-1", "step-1")));
        assertThat(lease).isNotNull();
        assertThat(lease.gatewayBaseUrl()).startsWith("http://127.0.0.1:").endsWith("/model/anthropic");

        HttpResponse<String> r = HttpClient.newHttpClient().send(HttpRequest.newBuilder(
                        URI.create(lease.gatewayBaseUrl() + "/v1/messages"))
                .header("x-api-key", lease.token()).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(
                        "{\"model\":\"claude-sonnet-4\",\"max_tokens\":8,\"messages\":[]}")).build(),
                HttpResponse.BodyHandlers.ofString());

        assertThat(r.statusCode()).isEqualTo(200);
        assertThat(r.body()).contains("\"text\":\"yes\"");
        assertThat(seen).singleElement().satisfies(s -> assertThat(s)
                .contains("key=sk-company", "claude-sonnet-4").doesNotContain(lease.token()));
        ArgumentCaptor<UsageContext> ctx = ArgumentCaptor.forClass(UsageContext.class);
        ArgumentCaptor<String> tokens = ArgumentCaptor.forClass(String.class);
        verify(recorder).record(ctx.capture(), tokens.capture());
        assertThat(ctx.getValue()).extracting(UsageContext::source, UsageContext::user, UsageContext::agentId,
                        UsageContext::taskId, UsageContext::sessionId, UsageContext::messageId, UsageContext::step,
                        UsageContext::runId)
                .containsExactly(UsageContext.SOURCE_GATEWAY, "alice", "agent-1", "task-1", "sess-1", "msg-1",
                        "step-1", "run-1");
        assertThat(tokens.getValue()).contains("\"input\":12", "\"cacheRead\":30", "\"cacheWrite\":4", "\"output\":5");

        grants.revoke(lease.token());
        assertThat(post(lease).statusCode()).as("an ended small call's token").isEqualTo(401);
    }

    @Test
    void aCallTheGatewayDoesNotServeKeepsItsDirectPath() {
        ModelRunLease kimi = TenantContext.call("acme", () -> grants.issueLocal("turn", "run", "alice", "kimi",
                "kimi-k2", Duration.ofMinutes(5), RunAttribution.NONE));
        assertThat(kimi).as("OpenAI-compatible CLI, served by the gateway").isNotNull();
        grants.revoke(kimi.token());
        assertThat(TenantContext.call("acme", () -> grants.issueLocal("turn", "run", "alice", "future-cli", "m",
                Duration.ofMinutes(5), RunAttribution.NONE))).as("a CLI the catalogue doesn't proxy").isNull();
    }

    private static HttpResponse<String> post(ModelRunLease lease) throws Exception {
        return HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create(lease.gatewayBaseUrl() + "/v1/messages"))
                .header("x-api-key", lease.token()).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(
                        "{\"model\":\"claude-sonnet-4\",\"max_tokens\":8,\"messages\":[]}")).build(),
                HttpResponse.BodyHandlers.ofString());
    }
}
