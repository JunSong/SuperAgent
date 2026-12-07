package com.superagent.worker.gateway;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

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
        FakeKeys keys = new FakeKeys();
        keys.pool("deepseek", "k-bad", stubBase, "sk-bad", "k-good", stubBase, "sk-good");
        UpstreamProxy proxy = new UpstreamProxy(keys, HttpClient.newHttpClient(), GatewayProxyTimeouts.TESTS);

        FakeKeys.Lease lease = keys.issue("deepseek", "deepseek-chat", "http://127.0.0.1:1");
        AtomicInteger headerStatus = new AtomicInteger(-1);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int status = proxy.forward(lease.token(), "anthropic", "/v1/messages",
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

        FakeKeys keys = new FakeKeys();
        keys.pool("deepseek", "k-bad", stubBase, "sk-bad", "k-good", stubBase, "sk-good");
        // One whole-request budget covers both attempts; the cancel must not wait for the hung body.
        UpstreamProxy proxy = new UpstreamProxy(keys, HttpClient.newHttpClient(), GatewayProxyTimeouts.ofSeconds(2, 2, 2, 5));

        FakeKeys.Lease lease = keys.issue("deepseek", "deepseek-chat", "http://127.0.0.1:1");
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        long started = System.nanoTime();
        int status = proxy.forward(lease.token(), "anthropic", "/v1/messages",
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
        FakeKeys keys = new FakeKeys();
        keys.pool("deepseek", "k1", stubBase, "sk-only");
        UpstreamProxy proxy = new UpstreamProxy(keys, HttpClient.newHttpClient(), GatewayProxyTimeouts.TESTS);

        FakeKeys.Lease lease = keys.issue("deepseek", "deepseek-chat", "http://127.0.0.1:1");
        AtomicInteger headerStatus = new AtomicInteger(-1);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int status = proxy.forward(lease.token(), "anthropic", "/v1/messages",
                "POST", Map.of(), "{\"model\":\"deepseek-chat\"}".getBytes(StandardCharsets.UTF_8),
                out, (code, ct) -> headerStatus.set(code));

        assertThat(status).isEqualTo(401);
        assertThat(headerStatus.get()).isEqualTo(401);
        assertThat(hits.get()).isEqualTo(1);
        assertThat(out.toString(StandardCharsets.UTF_8)).contains("unauthorized");
    }
}
