package com.superagent.worker.gateway;

import com.superagent.core.error.ForbiddenException;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The Worker's model gateway (12-06): runs on this machine call it at {@code ${model-gateway}/model/<protocol>/...}
 * with their run token where a key would go, and it forwards each call to the vendor with the company's key
 * ({@link UpstreamProxy}). On loopback only, like the file MCP: what reaches it is this machine's runs.
 */
public final class ModelGateway implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(ModelGateway.class);

    /** Larger request bodies are refused before reading on. */
    static final int MAX_BODY_BYTES = 8 * 1024 * 1024;
    private static final Set<String> PROTOCOLS = Set.of(UpstreamProxy.PROTOCOL_ANTHROPIC, UpstreamProxy.PROTOCOL_OPENAI,
            UpstreamProxy.PROTOCOL_GEMINI, UpstreamProxy.PROTOCOL_CODEBUDDY, UpstreamProxy.PROTOCOL_MINIMAX,
            UpstreamProxy.PROTOCOL_QODER);
    private static final String PREFIX = "/model/";

    private final HttpServer server;
    private final UpstreamProxy proxy;

    private ModelGateway(HttpServer server, UpstreamProxy proxy) {
        this.server = server;
        this.proxy = proxy;
    }

    /** Started on a free loopback port, with the timeouts from the environment (SUPERAGENT_GATEWAY_*, seconds). */
    public static ModelGateway start(Keys keys) throws IOException {
        return start(keys, GatewayProxyTimeouts.ofSeconds(env("SUPERAGENT_GATEWAY_CONNECT_TIMEOUT", 5),
                env("SUPERAGENT_GATEWAY_FIRST_BYTE_TIMEOUT", 30), env("SUPERAGENT_GATEWAY_IDLE_TIMEOUT", 120),
                env("SUPERAGENT_GATEWAY_REQUEST_TIMEOUT", 600)));
    }

    static ModelGateway start(Keys keys, GatewayProxyTimeouts timeouts) throws IOException {
        return start(new UpstreamProxy(keys, timeouts));
    }

    static ModelGateway start(UpstreamProxy proxy) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        ModelGateway g = new ModelGateway(server, proxy);
        server.createContext("/", g::handle);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.start();
        log.info("model gateway on {}", g.address());
        return g;
    }

    private static long env(String name, long fallback) {
        try {
            String v = System.getenv(name);
            return v == null || v.isBlank() ? fallback : Long.parseLong(v.strip());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    /** What runs are given in place of {@code ${model-gateway}}. */
    public String address() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @Override
    public void close() {
        server.stop(0);
        proxy.close();
    }

    private void handle(HttpExchange x) throws IOException {
        try (x) {
            String path = x.getRequestURI().getRawPath();
            int at = path.toLowerCase(Locale.ROOT).indexOf(PREFIX);
            String rest = at < 0 ? "" : path.substring(at + PREFIX.length());
            int slash = rest.indexOf('/');
            String protocol = (slash < 0 ? rest : rest.substring(0, slash)).toLowerCase(Locale.ROOT);
            if (!PROTOCOLS.contains(protocol)) {
                error(x, 404, "unknown protocol");
                return;
            }
            String token = token(x);
            if (token == null) {
                error(x, 401, "missing run token");
                return;
            }
            byte[] body = readBody(x);
            if (body == null) {
                error(x, 413, "request body too large");
                return;
            }
            String suffix = slash < 0 ? "" : rest.substring(slash);
            String query = x.getRequestURI().getRawQuery();
            if (query != null && !query.isBlank()) {
                suffix = suffix + "?" + query; // Gemini's streamGenerateContent?alt=sse
            }
            forward(x, token, protocol, suffix, body);
        }
    }

    private void forward(HttpExchange x, String token, String protocol, String suffix, byte[] body) throws IOException {
        AtomicBoolean answered = new AtomicBoolean(false);
        OutputStream out = x.getResponseBody();
        try {
            proxy.forward(token, protocol, suffix, x.getRequestMethod(), headers(x), body, out, (status, type) -> {
                x.getResponseHeaders().set("Content-Type", type == null || type.isBlank() ? "application/json" : type);
                try {
                    x.sendResponseHeaders(status, 0); // chunked: an SSE stream starts flowing at once
                    answered.set(true);
                } catch (IOException e) {
                    throw new java.io.UncheckedIOException(e);
                }
            });
        } catch (Keys.Refused e) {
            failed(x, answered, e.status(), e.getMessage(), e.retryAfterSeconds());
        } catch (ForbiddenException e) {
            failed(x, answered, 403, e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            failed(x, answered, 502, "upstream interrupted");
        } catch (IOException | RuntimeException e) {
            log.warn("gateway call failed: {}", e.toString());
            failed(x, answered, 502, e.getMessage() == null ? "upstream failed" : e.getMessage());
        }
    }

    /** Before the answer started: an error the CLI shows; after: the stream just ends. */
    private static void failed(HttpExchange x, AtomicBoolean answered, int status, String message) throws IOException {
        failed(x, answered, status, message, 0);
    }

    private static void failed(HttpExchange x, AtomicBoolean answered, int status, String message, int retryAfterSeconds)
            throws IOException {
        if (!answered.get()) {
            error(x, status, message, retryAfterSeconds);
        }
    }

    /** Anthropic-shaped, so CLIs show {@code error.message} rather than a bare status. */
    static void error(HttpExchange x, int status, String message) throws IOException {
        error(x, status, message, 0);
    }

    static void error(HttpExchange x, int status, String message, int retryAfterSeconds) throws IOException {
        String type = status == 401 ? "authentication_error" : status == 403 ? "permission_error"
                : status == 429 ? "rate_limit_error" : "api_error";
        if (status == 429 && retryAfterSeconds > 0) {
            x.getResponseHeaders().set("Retry-After", String.valueOf(retryAfterSeconds));
        }
        byte[] json = ("{\"type\":\"error\",\"error\":{\"type\":\"" + type + "\",\"message\":" + jsonString(message)
                + "}}").getBytes(StandardCharsets.UTF_8);
        x.getResponseHeaders().set("Content-Type", "application/json");
        x.sendResponseHeaders(status, json.length);
        x.getResponseBody().write(json);
    }

    private static String jsonString(String s) {
        StringBuilder sb = new StringBuilder("\"");
        for (char c : (s == null ? "" : s).toCharArray()) {
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> sb.append(c < 0x20 ? String.format("\\u%04x", (int) c) : String.valueOf(c));
            }
        }
        return sb.append('"').toString();
    }

    /** The run token, where the CLI puts a key: {@code Authorization: Bearer} or {@code x-api-key}. */
    static String token(HttpExchange x) {
        String auth = x.getRequestHeaders().getFirst("Authorization");
        String v = auth != null && !auth.isBlank() ? auth.strip()
                : x.getRequestHeaders().getFirst("x-api-key");
        if (v == null || v.isBlank()) {
            v = x.getRequestHeaders().getFirst("x-goog-api-key"); // Gemini CLI: the run token where the key goes
        }
        if (v == null || v.isBlank()) {
            return null;
        }
        v = v.strip();
        return v.regionMatches(true, 0, "Bearer ", 0, 7) ? v.substring(7).strip() : v;
    }

    private static Map<String, String> headers(HttpExchange x) {
        Map<String, String> map = new LinkedHashMap<>();
        x.getRequestHeaders().forEach((name, values) -> {
            List<String> v = values;
            if (v != null && !v.isEmpty()) {
                map.put(name, v.get(0));
            }
        });
        return map;
    }

    /** The whole body, or null when it's larger than allowed. */
    private static byte[] readBody(HttpExchange x) throws IOException {
        try (InputStream in = x.getRequestBody()) {
            byte[] buf = in.readNBytes(MAX_BODY_BYTES + 1);
            return buf.length > MAX_BODY_BYTES ? null : buf;
        }
    }
}
