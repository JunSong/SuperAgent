package com.superagent.worker.gateway;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** First-byte / idle / whole-request bounds on the upstream stream (#34 §4 / review I02). */
class UpstreamProxyTimeoutTest {

    private HttpServer stub;
    private final AtomicInteger hits = new AtomicInteger();

    @AfterEach
    void stopStub() {
        if (stub != null) {
            stub.stop(0);
            stub = null;
        }
    }

    @Test
    void firstByteTimeoutAbortsBeforeBody() throws Exception {
        String stubBase = startStub((exchange, out) -> {
            Thread.sleep(2_500);
            byte[] body = "{\"ok\":true}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            out.write(body);
        });

        GatewayProxyTimeouts tight = new GatewayProxyTimeouts(
                Duration.ofSeconds(5),
                Duration.ofMillis(400),
                Duration.ofSeconds(30),
                Duration.ofSeconds(30));
        UpstreamProxy proxy = proxy(stubBase, tight);

        assertThatThrownBy(() -> forward(proxy))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("first-byte timeout");
        // The request may reach the stub's handler only after the proxy gave up (a loaded machine): wait for it, then
        // check it came once, with no retry after the timeout.
        long until = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        while (hits.get() == 0 && System.nanoTime() < until) {
            Thread.sleep(20);
        }
        Thread.sleep(300);
        assertThat(hits.get()).isEqualTo(1);
    }

    @Test
    void reviewWholeRequestDeadlineMustCoverStreamingBody() throws Exception {
        // Headers immediately; trickle SSE every 100ms for > request timeout while staying under idle.
        String stubBase = startStub((exchange, out) -> {
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            long end = System.nanoTime() + Duration.ofMillis(1_500).toNanos();
            while (System.nanoTime() < end) {
                out.write("data: ping\n\n".getBytes(StandardCharsets.UTF_8));
                out.flush();
                Thread.sleep(100);
            }
        });

        GatewayProxyTimeouts tight = new GatewayProxyTimeouts(
                Duration.ofSeconds(5),
                Duration.ofSeconds(2),
                Duration.ofSeconds(1),
                Duration.ofMillis(400));
        UpstreamProxy proxy = proxy(stubBase, tight);

        assertThatThrownBy(() -> forward(proxy))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("request timeout");
        assertThat(hits.get()).isEqualTo(1);
    }

    @Test
    void blockedBodyReadIsInterruptedByRequestDeadlineWatcher() throws Exception {
        // Headers then silence: the reader blocks in InputStream.read until the watchdog closes it.
        // UpstreamProxy keeps JDK HttpRequest.timeout = request + slack so this path (not JDK) wins.
        String stubBase = startStub((exchange, out) -> {
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            // Stay quiet long enough for the client deadline; exit early if the client closed.
            long quietUntil = System.nanoTime() + Duration.ofSeconds(2).toNanos();
            while (System.nanoTime() < quietUntil) {
                Thread.sleep(50);
            }
        });

        GatewayProxyTimeouts tight = new GatewayProxyTimeouts(
                Duration.ofSeconds(5),
                Duration.ofSeconds(5),
                Duration.ofSeconds(10), // idle longer than request so the absolute deadline wins
                Duration.ofSeconds(1));
        UpstreamProxy proxy = proxy(stubBase, tight);

        assertThatThrownBy(() -> forward(proxy))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("upstream request timeout");
        assertThat(hits.get()).isEqualTo(1);
    }

    @Test
    void whenTheRequestBudgetIsShorterThanTheFirstByteWaitItsTimeoutSaysRequest() throws Exception {
        String stubBase = startStub((exchange, out) -> Thread.sleep(2_000));

        GatewayProxyTimeouts tight = new GatewayProxyTimeouts(
                Duration.ofSeconds(5),
                Duration.ofSeconds(10),
                Duration.ofSeconds(30),
                Duration.ofMillis(400));
        UpstreamProxy proxy = proxy(stubBase, tight);

        assertThatThrownBy(() -> forward(proxy))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("upstream request timeout");
    }

    private String startStub(StubHandler handler) throws IOException {
        hits.set(0);
        stub = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        stub.createContext("/v1/messages", exchange -> {
            hits.incrementAndGet();
            try (OutputStream out = exchange.getResponseBody()) {
                handler.handle(exchange, out);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (Exception ignored) {
                // client closed mid-stream
            } finally {
                exchange.close();
            }
        });
        stub.start();
        return "http://127.0.0.1:" + stub.getAddress().getPort();
    }

    private UpstreamProxy proxy(String stubBase, GatewayProxyTimeouts timeouts) {
        keys.pool("deepseek", "k1", stubBase, "sk-test");
        return new UpstreamProxy(keys, HttpClient.newHttpClient(), timeouts);
    }

    private final FakeKeys keys = new FakeKeys(); // per test: methods run in parallel

    private void forward(UpstreamProxy proxy) throws IOException, InterruptedException {
        FakeKeys.Lease lease = keys.issue("deepseek", "deepseek-chat", "http://127.0.0.1:1");
        String body = """
                {"model":"deepseek-chat","messages":[{"role":"user","content":"hi"}],"max_tokens":16}
                """;
        proxy.forward(lease.token(), "anthropic", "/v1/messages", "POST", Map.of(),
                body.getBytes(StandardCharsets.UTF_8), new ByteArrayOutputStream(), null);
    }

    @FunctionalInterface
    private interface StubHandler {
        void handle(com.sun.net.httpserver.HttpExchange exchange, OutputStream out) throws Exception;
    }
}
