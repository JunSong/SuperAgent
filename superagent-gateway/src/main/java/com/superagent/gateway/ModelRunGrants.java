package com.superagent.gateway;

import com.superagent.core.gateway.ModelRunLease;
import com.superagent.core.gateway.ModelRunLeaseService;
import com.superagent.core.gateway.RunAttribution;
import com.superagent.core.tenant.TenantContext;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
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
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * In-memory {@link ModelRunLeaseService}: model-run tokens (same lifecycle idea as MCP grants) issued per CLI process,
 * revoked when the run ends, never shared across companies. Every CLI whose protocol the gateway proxies runs through
 * it. The address a CLI is given is its Worker's own gateway ({@code ${model-gateway}}, 12-06: the gateway is in the
 * Worker), and a token is good only on the Worker its run was sent to ({@link #bind}). Expired / revoked entries are
 * swept on a timer so the map cannot grow without bound.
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
    /** Null in tests: a grant then carries no user key id. */
    private final ObjectProvider<GatewayUserKeys> userKeys;
    /** The control plane's own loopback gateway, for small calls; null in tests / when the gateway doesn't run here. */
    private ObjectProvider<ControlModelGateway> controlGateway;
    private final boolean sweepEnabled;
    private final long sweepIntervalSeconds;
    private final ScheduledExecutorService sweeper = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "gateway-run-token-sweep");
        t.setDaemon(true);
        return t;
    });

    @Autowired
    public ModelRunGrants(
            Clock clock,
            ObjectProvider<GatewayUserKeys> userKeys,
            @Value("${superagent.gateway.token-sweep.enabled:true}") boolean sweepEnabled,
            @Value("${superagent.gateway.token-sweep.interval-seconds:60}") long sweepIntervalSeconds) {
        this.clock = clock;
        this.userKeys = userKeys;
        this.sweepEnabled = sweepEnabled;
        this.sweepIntervalSeconds = Math.max(5, sweepIntervalSeconds);
    }

    /** Tests (no scheduled sweep, no user-key source). */
    public ModelRunGrants(Clock clock) {
        this(clock, null, false, 60);
    }

    /** Tests: with a user-key source, so issued grants carry their person's key id. */
    ModelRunGrants(Clock clock, ObjectProvider<GatewayUserKeys> userKeys) {
        this(clock, userKeys, false, 60);
    }

    /** Wired lazily: the gateway itself asks this for keys, so an eager reference would be a cycle. */
    @Autowired(required = false)
    void setControlGateway(ObjectProvider<ControlModelGateway> controlGateway) {
        this.controlGateway = controlGateway;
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
    public boolean serves(String cli) {
        return cli != null && !cli.isBlank() && gatewayServed(cli.strip().toLowerCase(Locale.ROOT));
    }

    @Override
    public ModelRunLease issue(String turnId, String runId, String payerUserId, String cli, String model, Duration ttl) {
        return issue(turnId, runId, payerUserId, cli, model, ttl, RunAttribution.NONE);
    }

    @Override
    public ModelRunLease issue(String turnId, String runId, String payerUserId, String cli, String model, Duration ttl,
                               RunAttribution attribution) {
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
        GatewayUserKeys keys = userKeys == null ? null : userKeys.getIfAvailable();
        String userKeyId = keys == null ? null : keys.ensure(payerUserId).id();
        String primary = model == null ? "" : model;
        ModelRunGrant grant = new ModelRunGrant(token, companyId, payerUserId, userKeyId, turnId, runId, cli,
                primary, attribution == null ? RunAttribution.NONE : attribution, exp, false, allowedModels(cli, primary));
        byToken.put(token, grant);
        return new ModelRunLease(token, gatewayBaseUrlFor(cli), runId, turnId, cli, grant.model());
    }

    /**
     * The models a run token allows: its own, plus the small helper of the same family where the CLI makes side calls
     * (Claude Code uses Haiku under a Sonnet/Opus conversation) (docs/superagent-agent-security.html §5.8).
     */
    static java.util.Set<String> allowedModels(String cli, String model) {
        java.util.Set<String> out = new java.util.LinkedHashSet<>();
        if (model != null && !model.isBlank()) {
            out.add(model.strip());
        }
        if (PROTOCOL_ANTHROPIC.equals(protocolFor(cli))) {
            out.add("haiku");
        }
        return out;
    }

    /**
     * A run token for one small call made by the control plane itself, bound to {@link ControlModelGateway#WORKER}
     * and addressed at the control plane's own loopback gateway. Null when the CLI's protocol isn't one the gateway
     * proxies (Gemini and other APIs stay direct).
     */
    @Override
    public ModelRunLease issueLocal(String turnId, String runId, String payerUserId, String cli, String model,
                                    Duration ttl, RunAttribution attribution) {
        if (!serves(cli)) {
            return null;
        }
        ControlModelGateway gateway = controlGateway == null ? null : controlGateway.getIfAvailable();
        String address = gateway == null ? null : gateway.address();
        if (address == null) {
            return null;
        }
        ModelRunLease lease = issue(turnId, runId, payerUserId, cli, model, ttl, attribution);
        bind(lease.token(), ControlModelGateway.WORKER);
        return new ModelRunLease(lease.token(), address + "/model/" + protocolFor(cli), lease.runId(), lease.turnId(),
                lease.cli(), lease.model());
    }

    /** Whether the gateway proxies this CLI's protocol (Anthropic / OpenAI / Gemini / CodeBuddy / MiniMax / Qoder). */
    static boolean gatewayServed(String cli) {
        return com.superagent.core.provider.ProviderCatalog.find(cli)
                .map(e -> e.access().protocol())
                .filter(com.superagent.core.provider.ProviderCatalog.GATEWAY_PROTOCOLS::contains)
                .isPresent();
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

    /** The person's internal key was revoked or rotated: every token issued under it ends. */
    void revokeByUserKey(String userKeyId) {
        if (userKeyId == null) {
            return;
        }
        byToken.replaceAll((k, g) -> userKeyId.equals(g.userKeyId()) ? g.revoke() : g);
    }

    @Override
    public void revokeRun(String runId) {
        if (runId == null) {
            return;
        }
        byToken.replaceAll((k, g) -> runId.equals(g.runId()) ? g.revoke() : g);
    }

    /** The security context a run token stands for (docs §5.1): company, payer, credential and attribution. */
    public com.superagent.core.security.RunContext contextOf(ModelRunGrant g) {
        if (g == null) {
            return null;
        }
        com.superagent.core.gateway.RunAttribution a = g.attribution();
        return new com.superagent.core.security.RunContext(g.companyId(), g.payerUserId(),
                com.superagent.core.security.RunContext.CREDENTIAL_COMPANY, a.agentId(), a.taskId(), a.step(),
                g.runId(), g.allowedModels());
    }

    @Override
    public int revokeByAgent(String agentId) {
        if (agentId == null) {
            return 0;
        }
        return revokeMatching(g -> g.usable(clock.instant()) && agentId.equals(g.attribution().agentId()));
    }

    @Override
    public int revokeByPayer(String companyId, String userId) {
        if (companyId == null || userId == null) {
            return 0;
        }
        return revokeMatching(g -> g.usable(clock.instant()) && companyId.equals(g.companyId())
                && userId.equals(g.payerUserId()));
    }

    private int revokeMatching(java.util.function.Predicate<ModelRunGrant> which) {
        int[] n = {0};
        byToken.replaceAll((k, g) -> {
            if (which.test(g)) {
                n[0]++;
                return g.revoke();
            }
            return g;
        });
        return n[0];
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
