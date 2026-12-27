package com.superagent.worker.gateway;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/** 12-06: a run calls its Worker's gateway with its run token; only the company's key, for its model, reaches the vendor. */
class ModelGatewayTest {

    private static final String KEY = "sk-company-never-in-the-run";

    private HttpServer vendor;
    private ModelGateway gateway;
    private final FakeKeys keys = new FakeKeys();
    private final List<String> seen = new CopyOnWriteArrayList<>();
    private final CountDownLatch tail = new CountDownLatch(1);

    @BeforeEach
    void start() throws IOException {
        vendor = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        vendor.setExecutor(Executors.newCachedThreadPool());
        vendor.createContext("/v1/messages", x -> {
            String body = new String(x.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            seen.add("key=" + x.getRequestHeaders().getFirst("x-api-key") + " auth=" + x.getRequestHeaders().getFirst("Authorization")
                    + " cookie=" + x.getRequestHeaders().getFirst("Cookie")
                    + " versions=" + x.getRequestHeaders().get("anthropic-version") + " body=" + body);
            x.getResponseHeaders().set("Content-Type", "text/event-stream");
            x.sendResponseHeaders(200, 0);
            try (OutputStream out = x.getResponseBody()) {
                out.write("event: message_start\ndata: {\"type\":\"message_start\",\"message\":{\"usage\":{\"input_tokens\":10}}}\n\n"
                        .getBytes(StandardCharsets.UTF_8));
                out.flush();
                if (body.contains("slow")) {
                    tail.await(5, TimeUnit.SECONDS); // the first chunk must already be with the run
                }
                out.write(("event: message_delta\ndata: {\"type\":\"message_delta\",\"usage\":{\"output_tokens\":5}}\n\n"
                        + "event: message_stop\ndata: {\"type\":\"message_stop\"}\n\n").getBytes(StandardCharsets.UTF_8));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        vendor.start();
        keys.pool("claude", "k1", "http://127.0.0.1:" + vendor.getAddress().getPort(), KEY);
        gateway = ModelGateway.start(keys, GatewayProxyTimeouts.TESTS);
    }

    @AfterEach
    void stop() {
        gateway.close();
        vendor.stop(0);
    }

    @Test
    void theCompanysKeyGoesToTheVendorInPlaceOfTheRunTokenAndWhatItUsedIsReported() throws Exception {
        FakeKeys.Lease run = keys.issue("claude", "claude-sonnet-4", gateway.address());
        String body = "{\"model\":\"claude-sonnet-4\",\"max_tokens\":8,\"messages\":[]}";

        HttpResponse<String> r = call(run, run.token(), body, "Cookie", "session=abc", "anthropic-version", "2023-06-01");

        assertThat(r.statusCode()).isEqualTo(200);
        assertThat(r.body()).contains("message_start", "message_delta");
        assertThat(seen).singleElement().satisfies(s -> assertThat(s)
                .contains("key=" + KEY, "auth=null", "cookie=null", "versions=[2023-06-01]", "body=" + body)
                .doesNotContain(run.token()));
        assertThat(keys.used).containsExactly("claude-sonnet-4 10/5");
    }

    @Test
    void aRequestBodyThatCarriesTheCompanysKeyOrTheRunTokenIsRefusedAndNeverReachesTheVendor() throws Exception {
        FakeKeys.Lease run = keys.issue("claude", "claude-sonnet-4", gateway.address());
        String leaking = "{\"model\":\"claude-sonnet-4\",\"max_tokens\":8,\"messages\":[{\"content\":\""
                + KEY + "\"}]}";

        HttpResponse<String> r = call(run, run.token(), leaking);

        assertThat(r.statusCode()).isEqualTo(403);
        assertThat(r.body()).contains("密钥");
        assertThat(seen).isEmpty();
        HttpResponse<String> withToken = call(run, run.token(), "{\"model\":\"claude-sonnet-4\",\"messages\":\""
                + run.token() + "\"}");
        assertThat(withToken.statusCode()).isEqualTo(403);
        assertThat(seen).isEmpty();
    }

    @Test
    void anEndedRunAnUnknownTokenOrAnotherModelGetsNothingFromTheVendor() throws Exception {
        FakeKeys.Lease run = keys.issue("claude", "claude-sonnet-4", gateway.address());
        String body = "{\"model\":\"claude-sonnet-4\",\"max_tokens\":8}";

        assertThat(call(run, KEY, body).statusCode()).isEqualTo(401); // the company's key itself is no run token
        assertThat(call(run, run.token(), "{\"model\":\"deepseek-chat\"}").statusCode()).isEqualTo(403);
        keys.revoke(run.token());
        HttpResponse<String> ended = call(run, run.token(), body);

        assertThat(ended.statusCode()).isEqualTo(401);
        assertThat(ended.body()).contains("authentication_error");
        assertThat(seen).isEmpty();
    }

    @Test
    void theAnswerStreamsThroughAsItComes() throws Exception {
        FakeKeys.Lease run = keys.issue("claude", "claude-sonnet-4", gateway.address());
        HttpResponse<InputStream> r = HttpClient.newHttpClient().send(request(run, run.token(),
                "{\"model\":\"claude-sonnet-4\",\"note\":\"slow\"}"), HttpResponse.BodyHandlers.ofInputStream());
        try (InputStream in = r.body()) {
            byte[] first = new byte[64];
            int n = in.read(first);
            assertThat(new String(first, 0, n, StandardCharsets.UTF_8)).contains("message_start");
            tail.countDown();
            assertThat(new String(in.readAllBytes(), StandardCharsets.UTF_8)).contains("message_delta");
        }
    }

    @Test
    void overTheGatewayLimitIsAnswered429WithRetryAfterAndNeverReachesTheVendor() throws Exception {
        FakeKeys local = new FakeKeys();
        local.pool("claude", "k1", "http://127.0.0.1:" + vendor.getAddress().getPort(), KEY);
        local.refuse = new Keys.Refused(429, "该用户每分钟模型调用次数已达上限（120）", 23);
        try (ModelGateway g = ModelGateway.start(local, GatewayProxyTimeouts.TESTS)) {
            FakeKeys.Lease run = local.issue("claude", "claude-sonnet-4", g.address());
            HttpResponse<String> r = call(run, run.token(), "{\"model\":\"claude-sonnet-4\"}");
            assertThat(r.statusCode()).isEqualTo(429);
            assertThat(r.headers().firstValue("Retry-After")).contains("23");
            assertThat(r.body()).contains("rate_limit_error").contains("每分钟模型调用次数已达上限");
            assertThat(seen).isEmpty();
        }
    }

    @Test
    void codebuddyMiniMaxAndQoderSwapTheirKeysInAndKeepTheirPaths() throws Exception {
        List<String> calls = new CopyOnWriteArrayList<>();
        HttpServer upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.setExecutor(Executors.newCachedThreadPool());
        upstream.createContext("/v2/chat/completions", x -> {
            calls.add("codebuddy auth=" + x.getRequestHeaders().getFirst("Authorization")
                    + " key=" + x.getRequestHeaders().getFirst("X-API-Key")
                    + " body=" + new String(x.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            reply(x, "{\"ok\":true}");
        });
        upstream.createContext("/anthropic/v1/messages", x -> {
            calls.add("minimax key=" + x.getRequestHeaders().getFirst("x-api-key")
                    + " version=" + x.getRequestHeaders().get("anthropic-version")
                    + " body=" + new String(x.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            reply(x, "{\"ok\":true}");
        });
        upstream.createContext("/qsvr/api/v1/responses", x -> {
            calls.add("qoder auth=" + x.getRequestHeaders().getFirst("Authorization")
                    + " query=" + x.getRequestURI().getRawQuery()
                    + " body=" + new String(x.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            reply(x, "{\"type\":\"response.completed\"}");
        });
        upstream.createContext("/qsvr/api/v3/model/list", x -> {
            calls.add("qoder-list method=" + x.getRequestMethod() + " auth="
                    + x.getRequestHeaders().getFirst("Authorization")
                    + " query=" + x.getRequestURI().getRawQuery());
            reply(x, "{\"qcode\":[]}");
        });
        upstream.start();
        FakeKeys local = new FakeKeys();
        String vendorBase = "http://127.0.0.1:" + upstream.getAddress().getPort();
        local.pool("codebuddy", "kb", vendorBase, KEY);
        local.pool("minimax", "km", vendorBase + "/anthropic", KEY);
        local.pool("qoder", "kq", vendorBase + "/qsvr", KEY);
        try (ModelGateway g = ModelGateway.start(local, GatewayProxyTimeouts.TESTS)) {
            FakeKeys.Lease cb = local.issue("codebuddy", "glm-5.2", g.address());
            assertThat(send(cb.gatewayBaseUrl() + "/v2/chat/completions", "POST", cb.token(),
                    "{\"model\":\"glm-5.2\"}").statusCode()).isEqualTo(200);

            FakeKeys.Lease mm = local.issue("minimax", "MiniMax-M3.1-Flash", g.address());
            assertThat(send(mm.gatewayBaseUrl() + "/v1/messages", "POST", mm.token(),
                    "{\"model\":\"MiniMax-M3.1-Flash\"}").statusCode()).isEqualTo(200);

            FakeKeys.Lease qd = local.issue("qoder", "auto", g.address());
            assertThat(send(qd.gatewayBaseUrl() + "/api/v1/responses?AgentId=agent_common", "POST", qd.token(),
                    "{\"model\":\"auto\"}").statusCode()).isEqualTo(200);
            assertThat(send(qd.gatewayBaseUrl() + "/api/v3/model/list?categories=qcode", "GET", qd.token(), null)
                    .statusCode()).isEqualTo(200);

            assertThat(calls).containsExactly(
                    "codebuddy auth=Bearer " + KEY + " key=" + KEY + " body={\"model\":\"glm-5.2\"}",
                    "minimax key=" + KEY + " version=[2023-06-01] body={\"model\":\"MiniMax-M3.1-Flash\"}",
                    "qoder auth=Bearer " + KEY + " query=AgentId=agent_common body={\"model\":\"auto\"}",
                    "qoder-list method=GET auth=Bearer " + KEY + " query=categories=qcode");
        } finally {
            upstream.stop(0);
        }
    }

    @Test
    void aVendorBaseEndingInV1TakesThePathOnce() {
        assertThat(UpstreamProxy.joinUrl("https://api.example.com/v1", "/v1/chat/completions"))
                .isEqualTo("https://api.example.com/v1/chat/completions");
        assertThat(UpstreamProxy.joinUrl("https://api.example.com/anthropic/", "/v1/messages"))
                .isEqualTo("https://api.example.com/anthropic/v1/messages");
    }

    private static HttpResponse<String> send(String url, String method, String token, String body)
            throws IOException, InterruptedException {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(20))
                .header("Authorization", "Bearer " + token).header("Content-Type", "application/json");
        b = "GET".equals(method) ? b.GET() : b.POST(HttpRequest.BodyPublishers.ofString(body));
        return HttpClient.newHttpClient().send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static void reply(com.sun.net.httpserver.HttpExchange x, String json) throws IOException {
        byte[] out = json.getBytes(StandardCharsets.UTF_8);
        x.getResponseHeaders().set("Content-Type", "application/json");
        x.sendResponseHeaders(200, out.length);
        try (OutputStream o = x.getResponseBody()) {
            o.write(out);
        }
    }

    private static HttpResponse<String> call(FakeKeys.Lease run, String token, String body, String... headers)
            throws IOException, InterruptedException {
        HttpRequest.Builder b = HttpRequest.newBuilder(request(run, token, body), (n, v) -> true);
        for (int i = 0; i + 1 < headers.length; i += 2) {
            b.header(headers[i], headers[i + 1]);
        }
        return HttpClient.newHttpClient().send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static HttpRequest request(FakeKeys.Lease run, String token, String body) {
        return HttpRequest.newBuilder(URI.create(run.gatewayBaseUrl() + "/v1/messages")).timeout(Duration.ofSeconds(20))
                .header("x-api-key", token).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build();
    }
}
