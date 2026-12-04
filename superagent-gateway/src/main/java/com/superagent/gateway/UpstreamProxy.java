package com.superagent.gateway;

import com.superagent.core.chat.RunCredential;
import com.superagent.core.error.ForbiddenException;
import com.superagent.core.provider.ProviderCatalog;
import com.superagent.core.tenant.TenantContext;
import com.superagent.platform.provider.CredentialService;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.Duration;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Forwards a model HTTP call to the company upstream with the real Key swapped in.
 * Streams the response body; never buffers the whole reply. Bounded connect / first-byte / idle / request timeouts
 * (#34 §4). Metering is shadow-only: when the vendor reports final usage, it is handed to {@link GatewayShadowUsage};
 * there is no quota reserve or freeze lifecycle here.
 */
@Component
public class UpstreamProxy {

    private static final Logger log = LoggerFactory.getLogger(UpstreamProxy.class);
    private static final Set<String> HOP_BY_HOP = Set.of(
            "connection", "keep-alive", "proxy-authenticate", "proxy-authorization",
            "te", "trailers", "transfer-encoding", "upgrade", "host", "content-length");
    /**
     * Explicit allow-list only (C3): never forward Cookie / session / internal auth to the vendor.
     * {@code anthropic-version} is set by {@link #applyCompanyAuth} only — forwarding the CLI's
     * copy would duplicate the header (JDK {@code header()} appends).
     */
    private static final Set<String> FORWARD_HEADERS = Set.of(
            "content-type", "accept", "anthropic-beta", "openai-beta");
    /** Extra room on JDK request timeout so {@link #pumpBody} / idle watchdogs fire first (r8 I-1). */
    static final Duration JDK_REQUEST_TIMEOUT_SLACK = Duration.ofMillis(250);
    /** Auth / rate-limit retries with another pool key before any bytes reach the CLI. */
    static final int MAX_KEY_ATTEMPTS = 3;

    private final CredentialService credentials;
    private final HttpClient http;
    private final Clock clock;
    private final GatewayProxyTimeouts timeouts;
    private final ScheduledExecutorService idleWatch = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "gateway-proxy-idle");
        t.setDaemon(true);
        return t;
    });
    private ModelRunGrantAccess grants; // null in some unit tests: skip live-token recheck
    private GatewayShadowUsage shadowUsage; // null in tests: no shadow row

    @Autowired
    public UpstreamProxy(
            CredentialService credentials,
            Clock clock,
            @Value("${superagent.gateway.connect-timeout-seconds:5}") long connectTimeoutSeconds,
            @Value("${superagent.gateway.first-byte-timeout-seconds:30}") long firstByteTimeoutSeconds,
            @Value("${superagent.gateway.idle-timeout-seconds:120}") long idleTimeoutSeconds,
            @Value("${superagent.gateway.request-timeout-seconds:600}") long requestTimeoutSeconds) {
        this(credentials,
                HttpClient.newBuilder()
                        .connectTimeout(Duration.ofSeconds(Math.max(1, connectTimeoutSeconds)))
                        .build(),
                clock,
                GatewayProxyTimeouts.ofSeconds(
                        connectTimeoutSeconds, firstByteTimeoutSeconds, idleTimeoutSeconds, requestTimeoutSeconds));
    }

    /** Tests inject a client pointed at a local stub. */
    public UpstreamProxy(CredentialService credentials, HttpClient http) {
        this(credentials, http, Clock.systemUTC());
    }

    public UpstreamProxy(CredentialService credentials, HttpClient http, Clock clock) {
        this(credentials, http, clock, GatewayProxyTimeouts.TESTS);
    }

    UpstreamProxy(CredentialService credentials, HttpClient http, Clock clock, GatewayProxyTimeouts timeouts) {
        this.credentials = credentials;
        this.http = http;
        this.clock = clock;
        this.timeouts = timeouts != null ? timeouts : GatewayProxyTimeouts.TESTS;
    }

    @PreDestroy
    void stopIdleWatch() {
        idleWatch.shutdownNow();
    }

    @Autowired(required = false)
    void setGrants(ModelRunGrantAccess grants) {
        this.grants = grants;
    }

    @Autowired(required = false)
    void setShadowUsage(GatewayShadowUsage shadowUsage) {
        this.shadowUsage = shadowUsage;
    }

    /**
     * @param protocol path segment ({@code anthropic} / {@code openai})
     * @param suffix   path after {@code /model/{protocol}}, e.g. {@code /v1/messages}
     * @param requestHeaders inbound headers (auth stripped by caller)
     * @param body     full request body (bounded by the controller); forwarded as-is
     * @param out      response body stream to the CLI
     * @param onResponseHeaders status + upstream Content-Type (nullable type)
     * @return upstream status code
     */
    public int forward(
            ModelRunGrant grant,
            String protocol,
            String suffix,
            String method,
            java.util.Map<String, String> requestHeaders,
            byte[] body,
            OutputStream out,
            java.util.function.BiConsumer<Integer, String> onResponseHeaders) throws IOException, InterruptedException {
        String normalizedSuffix = GatewayRoutePolicy.normalizeSuffix(suffix);
        GatewayRoutePolicy.assertAllowed(protocol, method, normalizedSuffix, grant.model(), body);
        try {
            return TenantContext.call(grant.companyId(), () -> {
                try {
                    long deadlineNanos = System.nanoTime() + timeouts.request().toNanos();
                    CredentialService.Choice choice = credentials.current(grant.cli());
                    for (int attempt = 1; attempt <= MAX_KEY_ATTEMPTS; attempt++) {
                        requireGrantStillUsable(grant);
                        RunCredential cred = choice.credential();
                        if (cred == null || cred.apiKey() == null || cred.apiKey().isBlank()) {
                            throw new ForbiddenException("本公司还没有配置 " + grant.cli() + " 的 API Key");
                        }
                        String upstreamBase = resolveUpstreamBase(grant.cli(), cred.baseUrl());
                        String target = joinUrl(upstreamBase, normalizedSuffix);
                        // JDK HttpRequest.timeout races our pumpBody watchdog on the same deadline and can
                        // throw HttpTimeoutException("request timed out") first. Keep a short slack so the
                        // custom absolute deadline / idle watcher owns the message and test coverage.
                        HttpRequest.Builder req = HttpRequest.newBuilder(URI.create(target))
                                .timeout(timeouts.request().plus(JDK_REQUEST_TIMEOUT_SLACK));
                        applyMethod(req, method, body);
                        copyForwardHeaders(requestHeaders, req);
                        applyCompanyAuth(req, protocol, cred);
                        log.debug("gateway forward model={} bytes={} attempt={} → {}", grant.model(),
                                body == null ? 0 : body.length, attempt, redact(target));

                        requireGrantStillUsable(grant);
                        HttpResponse<InputStream> resp = sendWithFirstByteTimeout(req.build(), deadlineNanos);
                        int status = resp.statusCode();
                        if (isFailoverStatus(status)) {
                            // Mark / rotate before any bytes reach the CLI. Empty → deliver this failure once.
                            var next = credentials.failover(grant.cli(), choice, "HTTP " + status);
                            if (next.isPresent() && attempt < MAX_KEY_ATTEMPTS) {
                                // Do not drain to EOF — a hung error body must not block the spare-key attempt.
                                cancelUpstream(resp);
                                choice = next.get();
                                continue;
                            }
                        }
                        // Deliver only after we know this response is final (no silent replay after success bytes).
                        if (onResponseHeaders != null) {
                            onResponseHeaders.accept(status,
                                    resp.headers().firstValue("content-type").orElse(null));
                        }
                        StreamingUsageProbe usageProbe = new StreamingUsageProbe();
                        try (InputStream in = resp.body()) {
                            pumpBody(in, out, usageProbe, deadlineNanos);
                        }
                        usageProbe.finish();
                        recordShadow(grant, usageProbe, body);
                        return status;
                    }
                    throw new ForbiddenException("本公司没有可用的 " + grant.cli() + " API Key");
                } catch (IOException e) {
                    throw new java.io.UncheckedIOException(e);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("upstream interrupted", e);
                }
            });
        } catch (java.io.UncheckedIOException e) {
            throw e.getCause();
        } catch (IllegalStateException e) {
            if (e.getCause() instanceof InterruptedException ie) {
                throw ie;
            }
            throw e;
        }
    }

    /** Only a completed stream with vendor usage leaves a shadow row; the response has already reached the CLI. */
    private void recordShadow(ModelRunGrant grant, StreamingUsageProbe usageProbe, byte[] body) {
        if (shadowUsage == null || usageProbe.total().isEmpty()) {
            return;
        }
        try {
            shadowUsage.record(grant, usageProbe.inputTokens(), usageProbe.outputTokens(),
                    GatewayRoutePolicy.requestModel(body));
        } catch (RuntimeException e) {
            log.warn("gateway shadow usage not recorded runId={}: {}", grant.runId(), e.toString());
        }
    }

    private HttpResponse<InputStream> sendWithFirstByteTimeout(
            HttpRequest request, long deadlineNanos) throws IOException, InterruptedException {
        // Do not coerce an expired (or sub-ms) budget into a 1ms send — that still starts outbound.
        long leftNanos = deadlineNanos - System.nanoTime();
        if (leftNanos <= 0) {
            throw new IOException("upstream request timeout after " + timeouts.request());
        }
        long remainingMs = TimeUnit.NANOSECONDS.toMillis(leftNanos);
        if (remainingMs <= 0) {
            throw new IOException("upstream request timeout after " + timeouts.request());
        }
        long waitMs = Math.min(timeouts.firstByte().toMillis(), remainingMs);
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
            if (System.nanoTime() >= deadlineNanos) {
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
     * Copy upstream chunks to the CLI. Closes the upstream stream on idle gap or absolute request deadline
     * (whole-request budget covers a trickle that never goes idle).
     */
    private void pumpBody(InputStream in, OutputStream out, StreamingUsageProbe usageProbe, long deadlineNanos)
            throws IOException {
        AtomicLong lastActivityNanos = new AtomicLong(System.nanoTime());
        AtomicBoolean finished = new AtomicBoolean(false);
        AtomicBoolean requestTimedOut = new AtomicBoolean(false);
        AtomicBoolean idleTimedOut = new AtomicBoolean(false);
        long idleNanos = timeouts.idle().toNanos();
        long checkMs = Math.min(250L, Math.max(25L, Math.min(timeouts.idle().toMillis(),
                timeouts.request().toMillis()) / 4));
        ScheduledFuture<?> watch = idleWatch.scheduleWithFixedDelay(() -> {
            if (finished.get()) {
                return;
            }
            long now = System.nanoTime();
            if (now >= deadlineNanos) {
                requestTimedOut.set(true);
                try {
                    in.close();
                } catch (IOException ignored) {
                    // reader will surface the close
                }
                return;
            }
            if (now - lastActivityNanos.get() > idleNanos) {
                idleTimedOut.set(true);
                try {
                    in.close();
                } catch (IOException ignored) {
                    // reader will surface the close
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
                lastActivityNanos.set(System.nanoTime());
                out.write(buf, 0, n);
                out.flush(); // SSE: push each chunk; do not sit on the servlet buffer
                usageProbe.accept(buf, 0, n);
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
            if (idleTimedOut.get() || System.nanoTime() - lastActivityNanos.get() > idleNanos) {
                throw new IOException("upstream idle timeout after " + timeouts.idle(), e);
            }
            throw e;
        } finally {
            finished.set(true);
            watch.cancel(false);
        }
    }

    private void requireGrantStillUsable(ModelRunGrant grant) {
        if (grants == null) {
            if (!grant.usable(clock.instant())) {
                throw new ModelRunGrants.UnauthorizedGatewayException("invalid or revoked run token");
            }
            return;
        }
        grants.requireUsable(grant);
    }

    private static boolean isFailoverStatus(int status) {
        return status == 401 || status == 403 || status == 429;
    }

    /**
     * Drop a failed-key response without waiting for its body to finish. Closing the stream cancels the
     * remaining download so a hung 401/429 body cannot stall failover past the shared request deadline.
     */
    static void cancelUpstream(HttpResponse<InputStream> resp) {
        if (resp == null) {
            return;
        }
        try {
            InputStream in = resp.body();
            if (in != null) {
                in.close();
            }
        } catch (IOException ignored) {
            // best-effort cancel before retrying with another key
        }
    }

    static String resolveUpstreamBase(String cli, String credentialBaseUrl) {
        if (credentialBaseUrl != null && !credentialBaseUrl.isBlank()) {
            return trimSlash(credentialBaseUrl);
        }
        return ProviderCatalog.find(cli)
                .map(e -> e.access().defaultBaseUrl())
                .map(UpstreamProxy::trimSlash)
                .orElseThrow(() -> new IllegalStateException("no default base URL for " + cli));
    }

    static String joinUrl(String base, String suffix) {
        String b = trimSlash(base);
        if (suffix == null || suffix.isBlank() || "/".equals(suffix)) {
            return b;
        }
        String s = suffix.startsWith("/") ? suffix : "/" + suffix;
        // OpenAI-compatible defaultBaseUrl already ends with /v1; CLI may still send /v1/... → strip one.
        if (b.endsWith("/v1") && s.startsWith("/v1/")) {
            s = s.substring(3);
        }
        return b + s;
    }

    private static void applyMethod(HttpRequest.Builder req, String method, byte[] body) {
        String m = method == null ? "POST" : method.toUpperCase(Locale.ROOT);
        HttpRequest.BodyPublisher pub = body == null
                ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofByteArray(body);
        switch (m) {
            case "GET" -> req.GET();
            case "DELETE" -> req.DELETE();
            case "PUT" -> req.PUT(pub);
            case "PATCH" -> req.method("PATCH", pub);
            default -> req.POST(pub);
        }
    }

    private static void copyForwardHeaders(java.util.Map<String, String> inbound, HttpRequest.Builder req) {
        if (inbound == null) {
            return;
        }
        for (var e : inbound.entrySet()) {
            String name = e.getKey();
            if (name == null) {
                continue;
            }
            String lower = name.toLowerCase(Locale.ROOT);
            if (HOP_BY_HOP.contains(lower) || !FORWARD_HEADERS.contains(lower)) {
                continue;
            }
            req.header(name, e.getValue());
        }
    }

    private static void applyCompanyAuth(HttpRequest.Builder req, String protocol, RunCredential cred) {
        if (ModelRunGrants.PROTOCOL_ANTHROPIC.equals(protocol)) {
            if (cred.bearer()) {
                req.header("Authorization", "Bearer " + cred.apiKey());
            } else {
                req.header("x-api-key", cred.apiKey());
            }
            req.header("anthropic-version", "2023-06-01");
            return;
        }
        if (cred.bearer() || ModelRunGrants.PROTOCOL_OPENAI.equals(protocol)) {
            req.header("Authorization", "Bearer " + cred.apiKey());
        } else {
            req.header("x-api-key", cred.apiKey());
        }
    }

    private static String trimSlash(String url) {
        return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
    }

    private static String redact(String url) {
        if (url == null) {
            return "";
        }
        int scheme = url.indexOf("://");
        if (scheme < 0) {
            return "[redacted]";
        }
        int path = url.indexOf('/', scheme + 3);
        return path < 0 ? url.substring(0, scheme + 3) + "…" : url.substring(0, path) + "/…";
    }
}
