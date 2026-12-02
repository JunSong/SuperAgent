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
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Failover must happen before any upstream body is delivered to the CLI. */
class UpstreamProxyFailoverTest {

    private HttpServer stub;
    private final AtomicInteger hits = new AtomicInteger();
    private final AtomicReference<String> seenAuth = new AtomicReference<>();
    private String stubBase;

    @BeforeEach
    void startStub() throws IOException {
        stub = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        stub.setExecutor(Executors.newCachedThreadPool());
        stub.createContext("/anthropic/v1/messages", exchange -> {
            int n = hits.incrementAndGet();
            seenAuth.set(exchange.getRequestHeaders().getFirst("x-api-key"));
            exchange.getRequestBody().readAllBytes();
            if (n == 1) {
                byte[] err = "{\"error\":\"unauthorized\"}".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(401, err.length);
                exchange.getResponseBody().write(err);
            } else {
                byte[] ok = "{\"usage\":{\"input_tokens\":3,\"output_tokens\":2}}".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, ok.length);
                exchange.getResponseBody().write(ok);
            }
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
    void firstKey401RetriesWithSpareBeforeCliSeesHeaders() throws Exception {
        Clock clock = Clock.fixed(Instant.parse("2026-11-15T12:00:00Z"), ZoneOffset.UTC);
        CredentialService.Choice bad = new CredentialService.Choice(
                new RunCredential("k-bad", stubBase, "sk-bad", false));
        CredentialService.Choice good = new CredentialService.Choice(
                new RunCredential("k-good", stubBase, "sk-good", false));
        CredentialService credentials = mock(CredentialService.class);
        when(credentials.current(eq("deepseek"))).thenReturn(bad);
        when(credentials.failover(eq("deepseek"), eq(bad), eq("HTTP 401"))).thenReturn(Optional.of(good));

        ModelRunGrants grants = new ModelRunGrants(Set.of("deepseek"), "http://cp", clock);
        UpstreamProxy proxy = new UpstreamProxy(credentials, HttpClient.newHttpClient(), clock);
        proxy.setGrants(grants);

        ModelRunLease lease = TenantContext.call("co1",
                () -> grants.issue("t", "r", "alice", "deepseek", "deepseek-chat", Duration.ofMinutes(5)));
        AtomicInteger headerStatus = new AtomicInteger(-1);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int status = proxy.forward(grants.require("Bearer " + lease.token()), "anthropic", "/v1/messages",
                "POST", Map.of("Content-Type", "application/json"),
                "{\"model\":\"deepseek-chat\",\"max_tokens\":8}".getBytes(StandardCharsets.UTF_8),
                out, (code, ct) -> headerStatus.set(code));

        assertThat(status).isEqualTo(200);
        assertThat(headerStatus.get()).isEqualTo(200); // CLI never saw the 401
        assertThat(hits.get()).isEqualTo(2);
        assertThat(seenAuth.get()).isEqualTo("sk-good");
        assertThat(out.toString(StandardCharsets.UTF_8)).contains("\"input_tokens\":3");
    }

    @Test
    void hung401BodyDoesNotBlockSpareKeyWithinDeadline() throws Exception {
        stub.stop(0);
        CountDownLatch secondFinished = new CountDownLatch(1);
        CountDownLatch firstBodyStarted = new CountDownLatch(1);
        // Stub may observe secondFinished / cancel after forward() already returned — wait before asserting.
        CountDownLatch holdObserved = new CountDownLatch(1);
        AtomicBoolean firstStillOpenWhenSecondDone = new AtomicBoolean();
        AtomicBoolean firstCancelledDuringHold = new AtomicBoolean();
        List<String> auths = new ArrayList<>();
        AtomicInteger headerDeliveries = new AtomicInteger();

        stub = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        stub.setExecutor(Executors.newCachedThreadPool()); // concurrent: first may hold body open
        stub.createContext("/anthropic/v1/messages", exchange -> {
            synchronized (auths) {
                auths.add(exchange.getRequestHeaders().getFirst("x-api-key"));
            }
            exchange.getRequestBody().readAllBytes();
            int n;
            synchronized (auths) {
                n = auths.size();
            }
            if (n == 1) {
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(401, 1_000_000); // claims a huge body
                try {
                    OutputStream body = exchange.getResponseBody();
                    body.write('{'); // start body, then stall
                    body.flush();
                    firstBodyStarted.countDown();
                    boolean secondDone = secondFinished.await(8, TimeUnit.SECONDS);
                    firstStillOpenWhenSecondDone.set(secondDone);
                } catch (IOException cancelled) {
                    // Client closed the stream (cancelUpstream) while we still owed the huge body —
                    // that is the non-drain path under load; count it as hold evidence.
                    firstBodyStarted.countDown();
                    firstCancelledDuringHold.set(true);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    holdObserved.countDown();
                }
                try {
                    exchange.close();
                } catch (RuntimeException ignored) {
                    // client already cancelled the hung body
                }
            } else {
                byte[] ok = "{\"usage\":{\"input_tokens\":11,\"output_tokens\":7}}".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, ok.length);
                exchange.getResponseBody().write(ok);
                exchange.close();
                secondFinished.countDown();
            }
        });
        stub.start();
        stubBase = "http://127.0.0.1:" + stub.getAddress().getPort() + "/anthropic";

        Clock clock = Clock.fixed(Instant.parse("2026-11-15T12:00:00Z"), ZoneOffset.UTC);
        CredentialService.Choice bad = new CredentialService.Choice(
                new RunCredential("k-bad", stubBase, "sk-bad", false));
        CredentialService.Choice good = new CredentialService.Choice(
                new RunCredential("k-good", stubBase, "sk-good", false));
        CredentialService credentials = mock(CredentialService.class);
        when(credentials.current(eq("deepseek"))).thenReturn(bad);
        when(credentials.failover(eq("deepseek"), eq(bad), eq("HTTP 401"))).thenReturn(Optional.of(good));

        ModelRunGrants grants = new ModelRunGrants(Set.of("deepseek"), "http://cp", clock);
        // Shared absolute budget must cover both attempts; cancel must not wait for the hung body.
        UpstreamProxy proxy = new UpstreamProxy(credentials, HttpClient.newHttpClient(), clock,
                GatewayProxyTimeouts.ofSeconds(2, 2, 2, 5));
        proxy.setGrants(grants);

        ModelRunLease lease = TenantContext.call("co1",
                () -> grants.issue("t", "r", "alice", "deepseek", "deepseek-chat", Duration.ofMinutes(5)));
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        long started = System.nanoTime();
        int status = proxy.forward(grants.require("Bearer " + lease.token()), "anthropic", "/v1/messages",
                "POST", Map.of(), "{\"model\":\"deepseek-chat\"}".getBytes(StandardCharsets.UTF_8),
                out, (code, ct) -> headerDeliveries.incrementAndGet());
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);

        assertThat(status).isEqualTo(200);
        assertThat(headerDeliveries.get()).isEqualTo(1);
        assertThat(out.toString(StandardCharsets.UTF_8)).contains("\"input_tokens\":11");
        assertThat(auths).containsExactly("sk-bad", "sk-good");
        assertThat(elapsedMs).isLessThan(4_000); // must not wait for the 1MB hung body
        assertThat(firstBodyStarted.await(1, TimeUnit.SECONDS))
                .as("hung 401 response body must have started (or been cancelled mid-write)")
                .isTrue();
        assertThat(holdObserved.await(2, TimeUnit.SECONDS))
                .as("hung stub must publish hold/cancel evidence after spare finished")
                .isTrue();
        // Cancel-not-drain: spare finishes while first is still held, or client already aborted the hold.
        assertThat(firstStillOpenWhenSecondDone.get() || firstCancelledDuringHold.get())
                .as("spare key must finish while first attempt is still held or already cancelled; "
                        + "stillOpen=%s cancelled=%s elapsedMs=%s",
                        firstStillOpenWhenSecondDone.get(), firstCancelledDuringHold.get(), elapsedMs)
                .isTrue();
    }

    @Test
    void noSpareKeyDeliversDiagnosticFailureOnce() throws Exception {
        Clock clock = Clock.fixed(Instant.parse("2026-11-15T12:00:00Z"), ZoneOffset.UTC);
        CredentialService.Choice only = new CredentialService.Choice(
                new RunCredential("k1", stubBase, "sk-only", false));
        CredentialService credentials = mock(CredentialService.class);
        when(credentials.current(eq("deepseek"))).thenReturn(only);
        when(credentials.failover(eq("deepseek"), any(), any())).thenReturn(Optional.empty());

        ModelRunGrants grants = new ModelRunGrants(Set.of("deepseek"), "http://cp", clock);
        UpstreamProxy proxy = new UpstreamProxy(credentials, HttpClient.newHttpClient(), clock);

        ModelRunLease lease = TenantContext.call("co1",
                () -> grants.issue("t", "r", "alice", "deepseek", "deepseek-chat", Duration.ofMinutes(5)));
        AtomicInteger headerStatus = new AtomicInteger(-1);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int status = proxy.forward(grants.require("Bearer " + lease.token()), "anthropic", "/v1/messages",
                "POST", Map.of(), "{\"model\":\"deepseek-chat\"}".getBytes(StandardCharsets.UTF_8),
                out, (code, ct) -> headerStatus.set(code));

        assertThat(status).isEqualTo(401);
        assertThat(headerStatus.get()).isEqualTo(401);
        assertThat(hits.get()).isEqualTo(1);
        assertThat(out.toString(StandardCharsets.UTF_8)).contains("unauthorized");
    }
}
