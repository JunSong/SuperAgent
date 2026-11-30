package com.superagent.gateway;

import com.superagent.core.chat.RunCredential;
import com.superagent.core.error.ForbiddenException;
import com.superagent.core.gateway.GatewayAttempt;
import com.superagent.core.gateway.GatewayInputBoundMode;
import com.superagent.core.gateway.GatewayMetering;
import com.superagent.core.gateway.GatewayPeriods;
import com.superagent.core.gateway.GatewayPolicy;
import com.superagent.core.gateway.GatewayQuotaMode;
import com.superagent.core.gateway.InputCountSource;
import com.superagent.core.provider.ProviderCatalog;
import com.superagent.core.tenant.TenantContext;
import com.superagent.gateway.count.InputCountRequest;
import com.superagent.gateway.count.InputCountResult;
import com.superagent.gateway.count.InputTokenCounterService;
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
import java.util.UUID;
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
 * Streams the response body; never buffers the whole reply. When {@link GatewayMetering} is present
 * and the payer has a LIMITED account, reserves tokens before the upstream call (#34 PR-03).
 * Bounded connect / first-byte / idle / request timeouts (#34 §4).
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

    private final CredentialService credentials;
    private final HttpClient http;
    private final Clock clock;
    private final QuotaReserveGate reserveGate;
    private final GatewayProxyTimeouts timeouts;
    private final InputTokenCounterService inputCounters;
    private final ScheduledExecutorService idleWatch = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "gateway-proxy-idle");
        t.setDaemon(true);
        return t;
    });
    private GatewayMetering metering; // null in tests / legacy: no ledger
    private ModelRunGrants grants; // null in some unit tests: skip live-token recheck
    private GatewayPolicyService policyService; // null in tests → soft heuristic only

    @Autowired
    public UpstreamProxy(
            CredentialService credentials,
            QuotaReserveGate reserveGate,
            Clock clock,
            InputTokenCounterService inputCounters,
            @Value("${superagent.gateway.connect-timeout-seconds:5}") long connectTimeoutSeconds,
            @Value("${superagent.gateway.first-byte-timeout-seconds:30}") long firstByteTimeoutSeconds,
            @Value("${superagent.gateway.idle-timeout-seconds:120}") long idleTimeoutSeconds,
            @Value("${superagent.gateway.request-timeout-seconds:600}") long requestTimeoutSeconds) {
        this(credentials,
                HttpClient.newBuilder()
                        .connectTimeout(Duration.ofSeconds(Math.max(1, connectTimeoutSeconds)))
                        .build(),
                clock,
                reserveGate,
                GatewayProxyTimeouts.ofSeconds(
                        connectTimeoutSeconds, firstByteTimeoutSeconds, idleTimeoutSeconds, requestTimeoutSeconds),
                inputCounters);
    }

    /** Tests inject a client pointed at a local stub. */
    public UpstreamProxy(CredentialService credentials, HttpClient http) {
        this(credentials, http, Clock.systemUTC());
    }

    public UpstreamProxy(CredentialService credentials, HttpClient http, Clock clock) {
        this(credentials, http, clock, new QuotaReserveGate(clock));
    }

    public UpstreamProxy(CredentialService credentials, HttpClient http, Clock clock, QuotaReserveGate reserveGate) {
        this(credentials, http, clock, reserveGate, GatewayProxyTimeouts.TESTS, InputTokenCounterService.alwaysHeuristic());
    }

    UpstreamProxy(CredentialService credentials, HttpClient http, Clock clock, QuotaReserveGate reserveGate,
                  GatewayProxyTimeouts timeouts) {
        this(credentials, http, clock, reserveGate, timeouts, InputTokenCounterService.alwaysHeuristic());
    }

    UpstreamProxy(CredentialService credentials, HttpClient http, Clock clock, QuotaReserveGate reserveGate,
                  GatewayProxyTimeouts timeouts, InputTokenCounterService inputCounters) {
        this.credentials = credentials;
        this.http = http;
        this.clock = clock;
        this.reserveGate = reserveGate != null ? reserveGate : new QuotaReserveGate(clock);
        this.timeouts = timeouts != null ? timeouts : GatewayProxyTimeouts.TESTS;
        this.inputCounters = inputCounters != null ? inputCounters : new InputTokenCounterService(http);
    }

    @PreDestroy
    void stopIdleWatch() {
        idleWatch.shutdownNow();
    }

    @Autowired(required = false)
    void setMetering(GatewayMetering metering) {
        this.metering = metering;
    }

    @Autowired(required = false)
    void setGrants(ModelRunGrants grants) {
        this.grants = grants;
    }

    @Autowired(required = false)
    void setPolicyService(GatewayPolicyService policyService) {
        this.policyService = policyService;
    }

    /**
     * @param protocol path segment ({@code anthropic} / {@code openai})
     * @param suffix   path after {@code /model/{protocol}}, e.g. {@code /v1/messages}
     * @param requestHeaders inbound headers (auth stripped by caller)
     * @param body     full request body (bounded by the controller)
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
        ReservationEstimator.Clamped clamped = ReservationEstimator.clamp(body, protocol, normalizedSuffix);
        try {
            return TenantContext.call(grant.companyId(), () -> {
                GatewayAttempt attempt = null;
                // sendClaimed: beginSend succeeded (RESERVED→SENDING). outboundStarted: sendAsync invoked.
                // Known-unsent failures after claim must abortUnsent, not markPending.
                boolean sendClaimed = false;
                AtomicBoolean outboundStarted = new AtomicBoolean(false);
                try {
                    // Grant + quota before any vendor count (keys / cost must not run for revoked or
                    // zero-quota payers). Whole-request deadline covers count + upstream.
                    requireGrantStillUsable(grant, null);
                    assertQuotaMayProceed(grant);
                    long deadlineNanos = System.nanoTime() + timeouts.request().toNanos();

                    CredentialService.Choice choice = credentials.current(grant.cli());
                    RunCredential cred = choice.credential();
                    if (cred == null || cred.apiKey() == null || cred.apiKey().isBlank()) {
                        throw new ForbiddenException("本公司还没有配置 " + grant.cli() + " 的 API Key");
                    }
                    String upstreamBase = resolveUpstreamBase(grant.cli(), cred.baseUrl());
                    GatewayPolicy policy = policyService != null ? policyService.get() : GatewayPolicy.defaults();
                    boolean hardPreferred = policy.inputBoundModeFor(grant.cli()) == GatewayInputBoundMode.PROVEN;
                    Duration countBudget = remainingBudget(deadlineNanos);
                    log.debug("gateway input-count start cli={} payer={} runId={} hardPreferred={}",
                            grant.cli(), grant.payerUserId(), grant.runId(), hardPreferred);
                    InputCountResult counted = inputCounters.count(new InputCountRequest(
                            grant.cli(), protocol, upstreamBase, cred.apiKey(), cred.bearer(),
                            clamped.body(), hardPreferred, countBudget));
                    // Recheck after count (revoke window between pre-count gate and reserve).
                    requireGrantStillUsable(grant, null);
                    // Soft count may fall back after the budget is gone — stop before reserve/outbound.
                    requireBudgetRemaining(deadlineNanos);
                    // Hard CLI: never fall back to bytes/4 (C under-shoots tools). Soft: warn+C already.
                    if (hardPreferred && counted.source() != InputCountSource.PROVIDER) {
                        throw new ForbiddenException(
                                "硬限额 CLI 的厂商 input count 未成功，拒绝出站（不会回落启发式）");
                    }
                    GatewayInputBoundMode boundMode = hardPreferred
                            ? GatewayInputBoundMode.PROVEN
                            : GatewayInputBoundMode.HEURISTIC;
                    ReservationEstimator.Prepared prepared = ReservationEstimator.prepare(
                            clamped.body(), protocol, normalizedSuffix, counted, boundMode);
                    attempt = openAttempt(grant, prepared.reservedTokens());
                    requireGrantStillUsable(grant, attempt);
                    // Reserve/wait may consume the rest of the budget — cancel unsent freeze, no outbound.
                    requireBudgetRemaining(deadlineNanos);

                    String target = joinUrl(upstreamBase, normalizedSuffix);
                    // JDK HttpRequest.timeout races our pumpBody watchdog on the same deadline and can
                    // throw HttpTimeoutException("request timed out") first. Keep a short slack so the
                    // custom absolute deadline / idle watcher owns the message and test coverage.
                    HttpRequest.Builder req = HttpRequest.newBuilder(URI.create(target))
                            .timeout(timeouts.request().plus(JDK_REQUEST_TIMEOUT_SLACK));
                    applyMethod(req, method, prepared.body());
                    copyForwardHeaders(requestHeaders, req);
                    applyCompanyAuth(req, protocol, cred);
                    int bodyBytes = prepared.body() == null ? 0 : prepared.body().length;
                    log.debug("gateway forward model={} bytes={} → {}", grant.model(), bodyBytes, redact(target));

                    if (attempt != null) {
                        requireGrantStillUsable(grant, attempt);
                        requireBudgetRemaining(deadlineNanos);
                        if (!metering.beginSend(attempt.id())) {
                            metering.cancel(attempt.id());
                            throw new ForbiddenException("无法取得发送权：预占已失效");
                        }
                        sendClaimed = true;
                        // beginSend (DB wait) may exhaust the budget — abort before HTTP.
                        requireBudgetRemaining(deadlineNanos);
                    }

                    requireGrantStillUsable(grant, attempt);
                    HttpResponse<InputStream> resp = sendWithFirstByteTimeout(
                            req.build(), deadlineNanos, () -> outboundStarted.set(true));
                    int status = resp.statusCode();
                    if (onResponseHeaders != null) {
                        onResponseHeaders.accept(status,
                                resp.headers().firstValue("content-type").orElse(null));
                    }
                    StreamingUsageProbe usageProbe = new StreamingUsageProbe();
                    try (InputStream in = resp.body()) {
                        pumpBody(in, out, usageProbe, deadlineNanos);
                    }
                    usageProbe.finish();
                    // Auth / rate-limit / upstream errors: mark the key failing so the next call uses another,
                    // then release the freeze when there is no usage to settle (not billed).
                    if (status == 401 || status == 403 || status == 429) {
                        credentials.failover(grant.cli(), choice, "HTTP " + status);
                    }
                    settleOrPending(attempt, usageProbe, status);
                    return status;
                } catch (IOException e) {
                    safeReleaseAttemptOnFailure(attempt, sendClaimed, outboundStarted.get());
                    throw new java.io.UncheckedIOException(e);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    safeReleaseAttemptOnFailure(attempt, sendClaimed, outboundStarted.get());
                    throw new IllegalStateException("upstream interrupted", e);
                } catch (RuntimeException e) {
                    safeReleaseAttemptOnFailure(attempt, sendClaimed, outboundStarted.get());
                    throw e;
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

    /**
     * Release ledger freeze after a failed forward. Distinguishes known-unsent (cancel / abortUnsent)
     * from uncertain outbound (markPending).
     */
    private void releaseAttemptOnFailure(GatewayAttempt attempt, boolean sendClaimed, boolean outboundStarted) {
        if (attempt == null || metering == null) {
            return;
        }
        if (outboundStarted) {
            metering.markPending(attempt.id());
        } else if (sendClaimed) {
            metering.abortUnsent(attempt.id());
        } else {
            metering.cancel(attempt.id());
        }
    }

    /** Same as {@link #releaseAttemptOnFailure}; swallows release failures so the original error surfaces. */
    private void safeReleaseAttemptOnFailure(GatewayAttempt attempt, boolean sendClaimed, boolean outboundStarted) {
        try {
            releaseAttemptOnFailure(attempt, sendClaimed, outboundStarted);
        } catch (RuntimeException ignored) {
            // keep freeze if release itself fails; caller still throws the original cause
        }
    }

    private HttpResponse<InputStream> sendWithFirstByteTimeout(
            HttpRequest request, long deadlineNanos, Runnable onOutboundStarted)
            throws IOException, InterruptedException {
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
        // Mark outbound only after sendAsync returns a future: a sync reject (executor saturated,
        // illegal request) never left the JVM and must abortUnsent, not markPending (R14 I-1).
        java.util.concurrent.CompletableFuture<HttpResponse<InputStream>> future;
        try {
            future = http.sendAsync(request, HttpResponse.BodyHandlers.ofInputStream());
        } catch (RuntimeException e) {
            throw new IOException("upstream send rejected before outbound: " + e.getMessage(), e);
        }
        if (onOutboundStarted != null) {
            onOutboundStarted.run();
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

    private void requireGrantStillUsable(ModelRunGrant grant, GatewayAttempt attempt) {
        if (grants == null) {
            if (!grant.usable(clock.instant())) {
                if (attempt != null && metering != null) {
                    metering.cancel(attempt.id());
                }
                throw new ModelRunGrants.UnauthorizedGatewayException("invalid or revoked run token");
            }
            return;
        }
        // Re-read the map entry: revoke() replaces the record; the caller's copy stays stale (C6).
        var live = grants.find(grant.token()).filter(g -> g.usable(clock.instant()));
        if (live.isEmpty()) {
            if (attempt != null && metering != null) {
                try {
                    metering.cancel(attempt.id());
                } catch (RuntimeException ignored) {
                    // best-effort
                }
            }
            throw new ModelRunGrants.UnauthorizedGatewayException("invalid or revoked run token");
        }
    }

    /**
     * Light pre-check before vendor count: no account / fully exhausted LIMITED payers must not
     * trigger a company-key count call. In-flight reserved may free room — those still proceed
     * to count and then {@link #openAttempt} (which waits via {@link QuotaReserveGate}).
     * Same-turn float continuation (B exactly spent, F unclaimed, prior live attempt) must also
     * reach authoritative {@code reserve} — do not treat {@code available=0 && reserved=0} alone
     * as terminal exhaustion.
     */
    private void assertQuotaMayProceed(ModelRunGrant grant) {
        if (metering == null) {
            return;
        }
        String period = GatewayPeriods.current(clock);
        var account = metering.findEmployee(period, grant.payerUserId());
        if (account.isEmpty()) {
            throw new ForbiddenException("本月尚未分配模型额度，无法调用受管网关");
        }
        var a = account.get();
        if (a.quotaMode() == GatewayQuotaMode.UNLIMITED) {
            return;
        }
        if (a.available() > 0 || a.reserved() > 0) {
            return;
        }
        boolean floatUnclaimed = a.floatTurnId() == null || a.floatTurnId().isBlank();
        boolean sameTurnFloatEligible = a.floatAllowance() > 0
                && floatUnclaimed
                && metering.hasAttemptForTurn(period, grant.payerUserId(), grant.turnId());
        if (!sameTurnFloatEligible) {
            throw new ForbiddenException("本月模型额度已用尽，无法调用受管网关");
        }
    }

    private void requireBudgetRemaining(long deadlineNanos) throws IOException {
        if (System.nanoTime() >= deadlineNanos) {
            throw new IOException("upstream request timeout after " + timeouts.request());
        }
    }

    private static Duration remainingBudget(long deadlineNanos) {
        long leftNanos = deadlineNanos - System.nanoTime();
        if (leftNanos <= 0) {
            return Duration.ofMillis(1);
        }
        return Duration.ofNanos(leftNanos);
    }

    private GatewayAttempt openAttempt(ModelRunGrant grant, long reservedTokens) {
        if (metering == null) {
            return null;
        }
        String period = GatewayPeriods.current(clock);
        var account = metering.findEmployee(period, grant.payerUserId());
        // Missing account is not unlimited (R02 / C4): refuse with zero outbound.
        if (account.isEmpty()) {
            throw new ForbiddenException("本月尚未分配模型额度，无法调用受管网关");
        }
        if (account.get().quotaMode() == GatewayQuotaMode.UNLIMITED) {
            return null; // explicit unlimited: no ledger gate
        }
        return reserveGate.reserve(metering, new GatewayMetering.ReserveRequest(
                UUID.randomUUID().toString(),
                grant.turnId(),
                grant.runId(),
                grant.payerUserId(),
                grant.cli(),
                grant.model(),
                period,
                reservedTokens));
    }

    /**
     * Prefer settle(A) when usage is present. A completed vendor error with no usage (401/403/429/5xx) is not
     * billed — release the freeze instead of freezing the employee's month as PENDING_RECONCILIATION.
     */
    private void settleOrPending(GatewayAttempt attempt, StreamingUsageProbe usageProbe, int status) {
        if (attempt == null || metering == null) {
            return;
        }
        var total = usageProbe.total();
        if (total.isPresent()) {
            long a = total.getAsLong();
            try {
                metering.settle(attempt.id(), a);
            } catch (RuntimeException e) {
                log.warn("gateway settle failed attempt={}: {}", attempt.id(), e.getMessage());
                metering.markPending(attempt.id(), a);
            }
            return;
        }
        if (isKnownUnbilledStatus(status)) {
            log.info("gateway settling unbilled attempt={} status={} as A=0", attempt.id(), status);
            try {
                metering.settle(attempt.id(), 0);
            } catch (RuntimeException e) {
                log.warn("gateway unbilled settle failed attempt={}: {}", attempt.id(), e.getMessage());
                metering.abortUnsent(attempt.id());
            }
            return;
        }
        metering.markPending(attempt.id());
    }

    /** Vendor rejected or failed the call before (or without) reporting usage — not a billable completion. */
    static boolean isKnownUnbilledStatus(int status) {
        return status == 401 || status == 403 || status == 429
                || status == 500 || status == 502 || status == 503 || status == 504 || status == 529;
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
