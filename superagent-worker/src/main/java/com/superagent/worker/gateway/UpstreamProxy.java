package com.superagent.worker.gateway;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;

/**
 * Forwards a run's model call to the vendor with the company's key in place of its run token (12-06: the gateway is in
 * the Worker). The key is asked for per call ({@link Keys}), so a run that ended gets none; it stays in memory for that
 * call only. Streams the answer through, never buffering it whole, under connect / first-byte / idle / whole-request
 * timeouts; a key refused or rate-limited before anything reached the CLI is swapped for the company's next one.
 */
public final class UpstreamProxy {

    private static final Logger log = LoggerFactory.getLogger(UpstreamProxy.class);

    public static final String PROTOCOL_ANTHROPIC = "anthropic";
    public static final String PROTOCOL_OPENAI = "openai";
    public static final String PROTOCOL_GEMINI = "gemini";
    public static final String PROTOCOL_CODEBUDDY = "codebuddy";
    public static final String PROTOCOL_MINIMAX = "minimax";
    public static final String PROTOCOL_QODER = "qoder";

    private static final Set<String> HOP_BY_HOP = Set.of(
            "connection", "keep-alive", "proxy-authenticate", "proxy-authorization",
            "te", "trailers", "transfer-encoding", "upgrade", "host", "content-length");
    /** Only these go to the vendor: never the run token, a cookie or anything else the CLI sent. */
    private static final Set<String> FORWARD_HEADERS = Set.of("content-type", "accept", "anthropic-beta", "openai-beta",
            "cosy-clienttype", "cosy-version", "x-request-id", "x-session-id", "x-request-set-id");
    /** Extra room on the JDK's own request timeout, so the deadline and idle watch here fire first. */
    static final Duration JDK_REQUEST_TIMEOUT_SLACK = Duration.ofMillis(250);
    /** Keys tried for one call before its failure goes to the CLI. */
    static final int MAX_KEY_ATTEMPTS = 3;

    private final Keys keys;
    private final HttpClient http;
    private final GatewayProxyTimeouts timeouts;
    private final ScheduledExecutorService idleWatch = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "gateway-proxy-idle");
        t.setDaemon(true);
        return t;
    });

    public UpstreamProxy(Keys keys, GatewayProxyTimeouts timeouts) {
        // HTTP/1.1 only: the default HTTP/2 over cleartext sends an h2c upgrade, and a Tomcat upstream answers
        // that with 413 when the upgrade request carries a body over its maxSavePostSize (4 KB) — every real prompt.
        this(keys, HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(timeouts.connect()).build(), timeouts);
    }

    UpstreamProxy(Keys keys, HttpClient http, GatewayProxyTimeouts timeouts) {
        this.keys = keys;
        this.http = http;
        this.timeouts = timeouts;
    }

    public void close() {
        idleWatch.shutdownNow();
    }

    /**
     * @param protocol       path segment the CLI called ({@code anthropic} / {@code openai})
     * @param suffix         path after {@code /model/{protocol}}, e.g. {@code /v1/messages}
     * @param requestHeaders what the CLI sent (only the allow-listed ones go on)
     * @param body           the whole request body, forwarded as is
     * @param out            the answer's body, to the CLI
     * @param onHeaders      the vendor's status and content type, once the answer is final
     * @return the vendor's status
     */
    public int forward(String token, String protocol, String suffix, String method, Map<String, String> requestHeaders,
                       byte[] body, OutputStream out, BiConsumer<Integer, String> onHeaders)
            throws IOException, InterruptedException {
        String callId = java.util.UUID.randomUUID().toString();
        try {
            return forward(token, callId, protocol, suffix, method, requestHeaders, body, out, onHeaders);
        } finally {
            try {
                keys.callEnded(token, callId);
            } catch (RuntimeException e) {
                log.debug("gateway call end not sent: {}", e.toString());
            }
        }
    }

    /**
     * Outbound content check (docs/superagent-agent-security.html §5.7): a request whose body carries the company's
     * model key or this run's token is refused with the reason, never forwarded and never silently rewritten.
     */
    static void assertNoKnownSecret(byte[] body, String... secrets) {
        if (body == null || body.length == 0) {
            return;
        }
        String text = new String(body, java.nio.charset.StandardCharsets.ISO_8859_1);
        for (String s : secrets) {
            if (s != null && s.length() >= 8 && text.contains(s)) {
                throw new com.superagent.core.error.ForbiddenException(
                        "请求内容里包含已知的公司密钥或运行令牌，已拒绝发送；请去掉密钥后重试");
            }
        }
    }

    private int forward(String token, String callId, String protocol, String suffix, String method,
                        Map<String, String> requestHeaders, byte[] body, OutputStream out,
                        BiConsumer<Integer, String> onHeaders) throws IOException, InterruptedException {
        String raw = suffix == null ? "" : suffix;
        int q = raw.indexOf('?');
        String query = q < 0 ? null : raw.substring(q + 1);
        String path = GatewayRoutePolicy.normalizeSuffix(q < 0 ? raw : raw.substring(0, q));
        Keys.Key key = keys.key(token, callId, null, null)
                .orElseThrow(() -> new Keys.Refused(403, "本公司没有可用的 API Key"));
        if (!protocol.equals(key.protocol())) {
            throw new Keys.Refused(403, "protocol mismatch for cli " + key.cli());
        }
        GatewayRoutePolicy.assertAllowed(protocol, method, path, key.model(), key.allowedModels(), body);
        assertNoKnownSecret(body, token, key.apiKey());
        long deadline = System.nanoTime() + timeouts.request().toNanos();
        for (int attempt = 1; ; attempt++) {
            String target = joinUrl(key.baseUrl(), path) + (query == null || query.isBlank() ? "" : "?" + query);
            HttpRequest.Builder req = HttpRequest.newBuilder(URI.create(target))
                    .timeout(timeouts.request().plus(JDK_REQUEST_TIMEOUT_SLACK));
            applyMethod(req, method, body);
            copyForwardHeaders(requestHeaders, req);
            applyKey(req, protocol, key);
            log.debug("gateway forward model={} bytes={} attempt={} → {}", key.model(), body == null ? 0 : body.length,
                    attempt, redact(target));
            HttpResponse<InputStream> resp = sendWithFirstByteTimeout(req.build(), deadline);
            int status = resp.statusCode();
            if (isFailoverStatus(status) && attempt < MAX_KEY_ATTEMPTS) {
                // Asking again also re-checks the token: a run that ended meanwhile gets no other key.
                Optional<Keys.Key> next = keys.key(token, callId, key, "HTTP " + status);
                if (next.isPresent()) {
                    cancelUpstream(resp); // a hung error body must not hold up the next key
                    key = next.get();
                    continue;
                }
            }
            if (onHeaders != null) {
                onHeaders.accept(status, resp.headers().firstValue("content-type").orElse(null));
            }
            StreamingUsageProbe usage = new StreamingUsageProbe();
            try (InputStream in = resp.body()) {
                pumpBody(in, out, usage, deadline);
            }
            usage.finish();
            report(token, key, usage, body);
            return status;
        }
    }

    /** Only a finished answer that says what it used is reported; the CLI has it already, so this never fails it. */
    private void report(String token, Keys.Key key, StreamingUsageProbe usage, byte[] body) {
        if (usage.total().isEmpty()) {
            return;
        }
        String model = key.model() != null && !key.model().isBlank() ? key.model() : GatewayRoutePolicy.requestModel(body);
        try {
            keys.used(token, model, usage.inputTokens(), usage.outputTokens(), usage.cacheReadTokens(),
                    usage.cacheWriteTokens());
        } catch (RuntimeException e) {
            log.warn("gateway usage not reported: {}", e.toString());
        }
    }

    private HttpResponse<InputStream> sendWithFirstByteTimeout(HttpRequest request, long deadlineNanos)
            throws IOException, InterruptedException {
        long leftNanos = deadlineNanos - System.nanoTime();
        if (leftNanos <= 0) { // an expired budget doesn't start a call
            throw new IOException("upstream request timeout after " + timeouts.request());
        }
        // When the request budget is the shorter limit, a timeout means the request deadline, even if the wait ends a
        // fraction of a millisecond early (a loaded machine can wake just before the deadline).
        boolean deadlineFirst = leftNanos <= timeouts.firstByte().toNanos();
        long waitMs = Math.max(1, TimeUnit.NANOSECONDS.toMillis(Math.min(timeouts.firstByte().toNanos(), leftNanos)));
        java.util.concurrent.CompletableFuture<HttpResponse<InputStream>> future;
        try {
            future = http.sendAsync(request, HttpResponse.BodyHandlers.ofInputStream());
        } catch (RuntimeException e) {
            throw new IOException("upstream send rejected before outbound: " + e.getMessage(), e);
        }
        try {
            return future.get(waitMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            future.cancel(true);
            if (deadlineFirst || System.nanoTime() >= deadlineNanos) {
                throw new IOException("upstream request timeout after " + timeouts.request(), e);
            }
            throw new IOException("upstream first-byte timeout after " + timeouts.firstByte(), e);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause() == null ? e : e.getCause();
            if (cause instanceof IOException io) {
                throw io;
            }
            if (cause instanceof InterruptedException ie) {
                throw ie;
            }
            throw new IOException("upstream send failed: " + cause.getMessage(), cause);
        }
    }

    /**
     * Copies the vendor's chunks to the CLI as they come. Closes the vendor's stream on an idle gap or at the whole
     * request's deadline (which also covers a trickle that never goes idle).
     */
    private void pumpBody(InputStream in, OutputStream out, StreamingUsageProbe usage, long deadlineNanos)
            throws IOException {
        AtomicLong lastActivity = new AtomicLong(System.nanoTime());
        AtomicBoolean finished = new AtomicBoolean(false);
        AtomicBoolean requestTimedOut = new AtomicBoolean(false);
        AtomicBoolean idleTimedOut = new AtomicBoolean(false);
        long idleNanos = timeouts.idle().toNanos();
        long checkMs = Math.min(250L, Math.max(25L, Math.min(timeouts.idle().toMillis(), timeouts.request().toMillis()) / 4));
        ScheduledFuture<?> watch = idleWatch.scheduleWithFixedDelay(() -> {
            if (finished.get()) {
                return;
            }
            long now = System.nanoTime();
            AtomicBoolean why = now >= deadlineNanos ? requestTimedOut : now - lastActivity.get() > idleNanos ? idleTimedOut : null;
            if (why != null) {
                why.set(true);
                try {
                    in.close();
                } catch (IOException ignored) {
                    // the reader sees the close
                }
            }
        }, checkMs, checkMs, TimeUnit.MILLISECONDS);
        try {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) >= 0) {
                if (System.nanoTime() >= deadlineNanos) {
                    throw new IOException("upstream request timeout after " + timeouts.request());
                }
                if (n == 0) {
                    continue;
                }
                lastActivity.set(System.nanoTime());
                out.write(buf, 0, n);
                out.flush(); // SSE: each chunk goes on at once
                usage.accept(buf, 0, n);
            }
            out.flush();
            if (requestTimedOut.get() || System.nanoTime() >= deadlineNanos) {
                throw new IOException("upstream request timeout after " + timeouts.request());
            }
            if (idleTimedOut.get()) {
                throw new IOException("upstream idle timeout after " + timeouts.idle());
            }
        } catch (IOException e) {
            if (requestTimedOut.get() || System.nanoTime() >= deadlineNanos) {
                throw new IOException("upstream request timeout after " + timeouts.request(), e);
            }
            if (idleTimedOut.get() || System.nanoTime() - lastActivity.get() > idleNanos) {
                throw new IOException("upstream idle timeout after " + timeouts.idle(), e);
            }
            throw e;
        } finally {
            finished.set(true);
            watch.cancel(false);
        }
    }

    private static boolean isFailoverStatus(int status) {
        return status == 401 || status == 403 || status == 429;
    }

    /** Drops a failed key's answer without waiting for its body: closing the stream cancels the rest. */
    static void cancelUpstream(HttpResponse<InputStream> resp) {
        try {
            InputStream in = resp.body();
            if (in != null) {
                in.close();
            }
        } catch (IOException ignored) {
            // best effort, before the next key
        }
    }

    static String joinUrl(String base, String suffix) {
        String b = base.endsWith("/") ? base.substring(0, base.length() - 1) : base;
        if (suffix == null || suffix.isBlank() || "/".equals(suffix)) {
            return b;
        }
        String s = suffix.startsWith("/") ? suffix : "/" + suffix;
        // An OpenAI-compatible base often ends with /v1 already, and the CLI may still send /v1/...: one is enough.
        if (b.endsWith("/v1") && s.startsWith("/v1/")) {
            s = s.substring(3);
        }
        return b + s;
    }

    private static void applyMethod(HttpRequest.Builder req, String method, byte[] body) {
        String m = method == null ? "POST" : method.toUpperCase(Locale.ROOT);
        HttpRequest.BodyPublisher pub = body == null ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofByteArray(body);
        switch (m) {
            case "GET" -> req.GET();
            case "DELETE" -> req.DELETE();
            case "PUT" -> req.PUT(pub);
            case "PATCH" -> req.method("PATCH", pub);
            default -> req.POST(pub);
        }
    }

    private static void copyForwardHeaders(Map<String, String> inbound, HttpRequest.Builder req) {
        if (inbound == null) {
            return;
        }
        inbound.forEach((name, value) -> {
            String lower = name == null ? "" : name.toLowerCase(Locale.ROOT);
            if (!HOP_BY_HOP.contains(lower) && FORWARD_HEADERS.contains(lower)) {
                req.header(name, value);
            }
        });
    }

    /** {@code anthropic-version} is set here alone: forwarding the CLI's too would send it twice. */
    private static void applyKey(HttpRequest.Builder req, String protocol, Keys.Key key) {
        if (PROTOCOL_GEMINI.equals(protocol)) {
            req.header("x-goog-api-key", key.apiKey()); // Gemini's own header; never forwarded from the CLI
            return;
        }
        if (PROTOCOL_CODEBUDDY.equals(protocol)) {
            // The CLI sends the key as both headers; the product gateway accepts either.
            req.header("Authorization", "Bearer " + key.apiKey());
            req.header("X-API-Key", key.apiKey());
            return;
        }
        if (PROTOCOL_QODER.equals(protocol)) {
            req.header("Authorization", "Bearer " + key.apiKey()); // personal access token
            return;
        }
        if (PROTOCOL_MINIMAX.equals(protocol)) {
            req.header("x-api-key", key.apiKey());
            req.header("anthropic-version", "2023-06-01");
            return;
        }
        if (key.bearer() || PROTOCOL_OPENAI.equals(protocol)) {
            req.header("Authorization", "Bearer " + key.apiKey());
        } else {
            req.header("x-api-key", key.apiKey());
        }
        if (PROTOCOL_ANTHROPIC.equals(protocol)) {
            req.header("anthropic-version", "2023-06-01");
        }
    }

    private static String redact(String url) {
        int scheme = url.indexOf("://");
        if (scheme < 0) {
            return "[redacted]";
        }
        int path = url.indexOf('/', scheme + 3);
        return path < 0 ? url.substring(0, scheme + 3) + "…" : url.substring(0, path) + "/…";
    }
}
