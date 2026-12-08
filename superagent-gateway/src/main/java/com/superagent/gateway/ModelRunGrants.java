package com.superagent.gateway;

import com.superagent.core.gateway.ModelRunLease;
import com.superagent.core.gateway.ModelRunLeaseService;
import com.superagent.core.tenant.TenantContext;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

/**
 * In-memory {@link ModelRunLeaseService}: model-run tokens (same lifecycle idea as MCP grants) issued per CLI process,
 * revoked when the run ends, never shared across companies. The address a CLI is given is its Worker's own gateway
 * ({@code ${model-gateway}}, 12-06: the gateway is in the Worker), and a token is good only on the Worker its run was
 * sent to ({@link #bind}). Managed-CLI membership comes from company {@link GatewayPolicyService} (or the process env
 * default). Expired / revoked entries are swept on a timer so the map cannot grow without bound.
 */
@Component
public class ModelRunGrants implements ModelRunLeaseService {

    private static final Logger log = LoggerFactory.getLogger(ModelRunGrants.class);

    public static final String PROTOCOL_ANTHROPIC = "anthropic";
    public static final String PROTOCOL_OPENAI = "openai";

    private final Map<String, ModelRunGrant> byToken = new ConcurrentHashMap<>();
    /** The Worker each token's run was sent to: the only one that may use it. */
    private final Map<String, String> boundTo = new ConcurrentHashMap<>();
    /** The hash of a token a CLI taken back after a restart holds → the token it stands for now. */
    private final Map<String, String> standIns = new ConcurrentHashMap<>();
    private final SecureRandom random = new SecureRandom();
    private final Clock clock;
    private final Predicate<String> managedCheck;
    private final boolean sweepEnabled;
    private final long sweepIntervalSeconds;
    private final ScheduledExecutorService sweeper = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "gateway-run-token-sweep");
        t.setDaemon(true);
        return t;
    });

    @Autowired
    public ModelRunGrants(
            GatewayPolicyService policy,
            Clock clock,
            @Value("${superagent.gateway.token-sweep.enabled:true}") boolean sweepEnabled,
            @Value("${superagent.gateway.token-sweep.interval-seconds:60}") long sweepIntervalSeconds) {
        this(policy::managed, clock, sweepEnabled, sweepIntervalSeconds);
    }

    /** Test / explicit wiring with a fixed managed set (no scheduled sweep). */
    public ModelRunGrants(Set<String> managedClis, Clock clock) {
        this(cli -> cli != null && Set.copyOf(managedClis).contains(cli.toLowerCase(Locale.ROOT)), clock, false, 60);
    }

    /** Tests: policy-driven managed check (no scheduled sweep). */
    ModelRunGrants(Predicate<String> managedCheck, Clock clock) {
        this(managedCheck, clock, false, 60);
    }

    private ModelRunGrants(Predicate<String> managedCheck, Clock clock, boolean sweepEnabled, long sweepIntervalSeconds) {
        this.clock = clock;
        this.managedCheck = managedCheck;
        this.sweepEnabled = sweepEnabled;
        this.sweepIntervalSeconds = Math.max(5, sweepIntervalSeconds);
    }

    @EventListener(ApplicationReadyEvent.class)
    void startSweep() {
        if (!sweepEnabled) {
            return;
        }
        sweeper.scheduleWithFixedDelay(this::sweepSafely, sweepIntervalSeconds, sweepIntervalSeconds, TimeUnit.SECONDS);
        log.info("gateway run-token sweep started (interval={}s)", sweepIntervalSeconds);
    }

    @PreDestroy
    void stopSweep() {
        sweeper.shutdownNow();
    }

    /**
     * Drop expired and revoked tokens from the in-memory map. Returns how many entries were removed.
     */
    int sweepExpired() {
        Instant now = clock.instant();
        int[] removed = {0};
        byToken.entrySet().removeIf(e -> {
            if (e.getValue().usable(now)) {
                return false;
            }
            removed[0]++;
            boundTo.remove(e.getKey());
            return true;
        });
        return removed[0];
    }

    private void sweepSafely() {
        try {
            int n = sweepExpired();
            if (n > 0) {
                log.debug("gateway run-token sweep removed={}", n);
            }
        } catch (RuntimeException e) {
            log.warn("gateway run-token sweep failed: {}", e.getMessage());
        }
    }

    @Override
    public boolean managed(String cli) {
        return managedCheck.test(cli);
    }

    @Override
    public ModelRunLease issue(String turnId, String runId, String payerUserId, String cli, String model, Duration ttl) {
        String companyId = TenantContext.require();
        if (turnId == null || turnId.isBlank() || runId == null || runId.isBlank()) {
            throw new IllegalArgumentException("turnId and runId are required");
        }
        if (payerUserId == null || payerUserId.isBlank() || cli == null || cli.isBlank()) {
            throw new IllegalArgumentException("payerUserId and cli are required");
        }
        Duration life = ttl == null || ttl.isNegative() || ttl.isZero() ? Duration.ofHours(1) : ttl;
        String token = newToken();
        Instant exp = clock.instant().plus(life);
        ModelRunGrant grant = new ModelRunGrant(token, companyId, payerUserId, turnId, runId, cli,
                model == null ? "" : model, exp, false);
        byToken.put(token, grant);
        return new ModelRunLease(token, gatewayBaseUrlFor(cli), runId, turnId, cli, grant.model());
    }

    @Override
    public void revoke(String token) {
        if (token == null) {
            return;
        }
        byToken.computeIfPresent(token, (k, g) -> g.revoke());
        standIns.values().remove(token);
    }

    @Override
    public void standIn(String standingHash, String token, String worker) {
        if (standingHash != null && byToken.containsKey(token)) {
            standIns.put(standingHash, token);
            if (worker != null) {
                boundTo.put(token, worker);
            }
        }
    }

    /** {@code token} itself, or the one it stands for when a CLI taken back after a restart presents it. */
    private String current(String token) {
        if (byToken.containsKey(token) || standIns.isEmpty()) {
            return token;
        }
        String now = standIns.get(com.superagent.core.process.RunAdoption.hash(token));
        return now != null ? now : token;
    }

    @Override
    public void revokeRun(String runId) {
        if (runId == null) {
            return;
        }
        byToken.replaceAll((k, g) -> runId.equals(g.runId()) ? g.revoke() : g);
    }

    /** Resolves a Bearer (or raw) token; throws if missing / expired / revoked. */
    public ModelRunGrant require(String authorizationHeader) {
        String token = extractToken(authorizationHeader);
        if (token == null) {
            throw new UnauthorizedGatewayException("missing run token");
        }
        ModelRunGrant grant = byToken.get(current(token));
        if (grant == null || !grant.usable(clock.instant())) {
            throw new UnauthorizedGatewayException("invalid or revoked run token");
        }
        return grant;
    }

    public Optional<ModelRunGrant> find(String token) {
        return token == null ? Optional.empty() : Optional.ofNullable(byToken.get(current(token)));
    }

    /** The live tokens of {@code company}'s runs not yet sent anywhere. */
    java.util.List<String> unsent(String company) {
        Instant now = clock.instant();
        return byToken.values().stream().filter(g -> g.usable(now) && company.equals(g.companyId())
                && !boundTo.containsKey(g.token())).map(ModelRunGrant::token).toList();
    }

    /** {@code token}'s run went to {@code worker}: good there from now on, and only there (the first one it went to). */
    void bind(String token, String worker) {
        if (byToken.containsKey(token)) {
            boundTo.putIfAbsent(token, worker);
        }
    }

    /** The Worker {@code token}'s run was sent to, if it was. */
    Optional<String> boundTo(String token) {
        return token == null ? Optional.empty() : Optional.ofNullable(boundTo.get(current(token)));
    }

    /** How many upstream-facing grants are currently open (tests). */
    int openCount() {
        Instant now = clock.instant();
        return (int) byToken.values().stream().filter(g -> g.usable(now)).count();
    }

    /** The run's own Worker's gateway: that Worker puts its address in. */
    static String gatewayBaseUrlFor(String cli) {
        return com.superagent.core.process.Placeholders.MODEL_GATEWAY + "/model/" + protocolFor(cli);
    }

    public static String protocolFor(String cli) {
        return com.superagent.core.provider.ProviderCatalog.find(cli)
                .map(e -> e.access().protocol())
                .filter(p -> p != null && !p.isBlank() && !"other".equals(p))
                .orElse(PROTOCOL_OPENAI);
    }

    static String extractToken(String authorizationHeader) {
        if (authorizationHeader == null || authorizationHeader.isBlank()) {
            return null;
        }
        String v = authorizationHeader.trim();
        if (v.regionMatches(true, 0, "Bearer ", 0, 7)) {
            return v.substring(7).trim();
        }
        // Some CLIs put the opaque token where an API key would go (x-api-key).
        return v;
    }

    private String newToken() {
        byte[] bytes = new byte[24];
        random.nextBytes(bytes);
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(String.format("%02x", b));
        }
        return sb.toString();
    }

    /** Token missing, expired or revoked. */
    public static class UnauthorizedGatewayException extends RuntimeException {
        public UnauthorizedGatewayException(String message) {
            super(message);
        }
    }
}
