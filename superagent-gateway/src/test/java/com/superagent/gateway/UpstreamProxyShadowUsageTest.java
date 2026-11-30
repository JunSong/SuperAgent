package com.superagent.gateway;

import com.sun.net.httpserver.HttpServer;
import com.superagent.core.chat.RunCredential;
import com.superagent.core.gateway.ModelRunLease;
import com.superagent.core.tenant.TenantContext;
import com.superagent.core.usage.UsageContext;
import com.superagent.core.usage.UsageRecorder;
import com.superagent.platform.provider.CredentialService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;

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
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Shadow metering: a completed call with vendor usage leaves a gateway row carrying the run id; nothing else is held. */
class UpstreamProxyShadowUsageTest {

    private final Clock clock = Clock.fixed(Instant.parse("2026-11-15T12:00:00Z"), ZoneOffset.UTC);
    private final AtomicBoolean rateLimited = new AtomicBoolean();
    private HttpServer stub;
    private String stubBase;
    private UsageRecorder recorder;
    private CredentialService credentials;
    private ModelRunGrants grants;
    private UpstreamProxy proxy;

    @BeforeEach
    void setUp() throws IOException {
        rateLimited.set(false);
        stub = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        stub.createContext("/openai/v1/chat/completions", exchange -> {
            if (rateLimited.get()) {
                byte[] body = "{\"error\":{\"message\":\"rate limit\"}}".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(429, body.length);
                exchange.getResponseBody().write(body);
                exchange.close();
                return;
            }
            byte[] body = """
                    data: {"choices":[{"delta":{"content":"hi"}}]}

                    data: {"choices":[],"usage":{"prompt_tokens":10,"completion_tokens":5}}

                    data: [DONE]

                    """.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        stub.createContext("/openai/v1/responses", exchange -> {
            // Stream ends in an error before usage is final: nothing to record.
            byte[] body = "data: {\"type\":\"response.created\"}\n\ndata: {\"type\":\"error\",\"error\":{\"type\":\"overloaded_error\"}}\n\n"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        stub.start();
        stubBase = "http://127.0.0.1:" + stub.getAddress().getPort() + "/openai";

        recorder = mock(UsageRecorder.class);
        @SuppressWarnings("unchecked")
        ObjectProvider<UsageRecorder> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(recorder);
        credentials = mock(CredentialService.class);
        grants = new ModelRunGrants(Set.of("deepseek"), "http://cp", clock);
        proxy = new UpstreamProxy(credentials, HttpClient.newHttpClient(), clock);
        proxy.setGrants(grants);
        proxy.setShadowUsage(new GatewayShadowUsage(provider));
    }

    @AfterEach
    void stop() {
        stub.stop(0);
    }

    @Test
    void completedCallWithUsageRecordsGatewayRowWithRunId() throws Exception {
        when(credentials.current(eq("deepseek")))
                .thenReturn(new CredentialService.Choice(new RunCredential("k1", stubBase, "sk", false)));
        String runId = UUID.randomUUID().toString();

        int status = forward(runId, "openai", "/v1/chat/completions");

        assertThat(status).isEqualTo(200);
        ArgumentCaptor<UsageContext> ctx = ArgumentCaptor.forClass(UsageContext.class);
        ArgumentCaptor<String> tokens = ArgumentCaptor.forClass(String.class);
        verify(recorder).record(ctx.capture(), tokens.capture());
        assertThat(ctx.getValue().source()).isEqualTo(UsageContext.SOURCE_GATEWAY);
        assertThat(ctx.getValue().user()).isEqualTo("alice");
        assertThat(ctx.getValue().cli()).isEqualTo("deepseek");
        assertThat(ctx.getValue().runId()).isEqualTo(runId);
        assertThat(tokens.getValue()).contains("\"model\":\"deepseek-chat\"", "\"input\":10", "\"output\":5");
    }

    @Test
    void noUsageRecordsNothing() throws Exception {
        when(credentials.current(eq("deepseek")))
                .thenReturn(new CredentialService.Choice(new RunCredential("k1", stubBase, "sk", false)));

        forward("run-no-usage", "openai", "/v1/responses");

        verify(recorder, never()).record(any(), any());
    }

    @Test
    void vendorRateLimitFailsOverKeyAndRecordsNothing() throws Exception {
        CredentialService.Choice choice = new CredentialService.Choice(new RunCredential("k1", stubBase, "sk", false));
        when(credentials.current(eq("deepseek"))).thenReturn(choice);
        when(credentials.failover(eq("deepseek"), eq(choice), eq("HTTP 429"))).thenReturn(Optional.empty());
        rateLimited.set(true);

        int status = forward("run-429", "openai", "/v1/chat/completions");

        assertThat(status).isEqualTo(429);
        verify(credentials).failover(eq("deepseek"), eq(choice), eq("HTTP 429"));
        verify(recorder, never()).record(any(), any());
    }

    private int forward(String runId, String protocol, String suffix) throws Exception {
        ModelRunLease lease = TenantContext.call("co1",
                () -> grants.issue("t1", runId, "alice", "deepseek", "deepseek-chat", Duration.ofMinutes(5)));
        byte[] body = "{\"model\":\"deepseek-chat\",\"max_tokens\":100}".getBytes(StandardCharsets.UTF_8);
        return proxy.forward(grants.require("Bearer " + lease.token()), protocol, suffix, "POST", Map.of(), body,
                new ByteArrayOutputStream(), (c, ct) -> {
                });
    }
}
