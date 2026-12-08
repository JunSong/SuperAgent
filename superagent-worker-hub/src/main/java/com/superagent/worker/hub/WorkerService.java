package com.superagent.worker.hub;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.superagent.core.error.ForbiddenException;
import com.superagent.core.error.NotFoundException;
import com.superagent.core.tenant.Company;
import com.superagent.core.tenant.TenantContext;
import com.superagent.core.worker.Worker;
import com.superagent.core.worker.WorkerStore;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * The platform's Workers. A new one registers with the platform's registration token and is given its own credential;
 * it connects with that from then on. Only the platform operator's admins (the built-in company) manage them: they're
 * the platform's machines, not a company's.
 */
@Service
public class WorkerService {

    private static final SecureRandom RANDOM = new SecureRandom();
    static final String CREDENTIAL = "lwk_";
    static final String REGISTRATION = "lwr_";
    /** An employee's binding code, for their own computer (v0.4 §7). */
    static final String BINDING = "lwb_";
    /** How long a binding code works. */
    static final java.time.Duration BINDING_LIFE = java.time.Duration.ofMinutes(15);
    private static final ObjectMapper JSON = new ObjectMapper();

    private final WorkerStore store;
    private final WorkerRegistry registry;
    private final String minVersion;

    public WorkerService(WorkerStore store, WorkerRegistry registry) {
        this(store, registry, "");
    }

    /** {@code minVersion}: the lowest Worker program version that may register (v0.4 §4); blank: any. */
    @org.springframework.beans.factory.annotation.Autowired
    public WorkerService(WorkerStore store, WorkerRegistry registry,
                         @org.springframework.beans.factory.annotation.Value("${superagent.worker.min-version:}") String minVersion) {
        this.store = store;
        this.registry = registry;
        this.minVersion = minVersion == null ? "" : minVersion.strip();
    }

    /** In what a Worker reported: its program's version; and why it was last refused (shown on the Workers page). */
    static final String VERSION = "version", REFUSED = "refused";

    /**
     * Why a Worker of {@code version} may not register: it's below the minimum. One that reports no version (from
     * before 1.9) or no number counts as below any minimum.
     */
    Optional<String> tooOld(String version) {
        if (minVersion.isEmpty() || Versions.compare(version, minVersion) >= 0) {
            return Optional.empty();
        }
        return Optional.of("Worker 版本 " + (version == null || version.isBlank() ? "未知" : version)
                + " 低于要求的最低版本 " + minVersion + "：请升级这台 Worker");
    }

    /** A known Worker refused (too old): what it reported and why, for the page; it stays as it was otherwise. */
    void refused(Worker w, String name, Map<String, Object> info, String version, String why) {
        Map<String, Object> noted = new LinkedHashMap<>(info);
        noted.put(REFUSED, why);
        store.registered(w.id(), name(name), isolation(info), capacity(info), version, json(noted), Instant.now());
    }

    /**
     * Who connects: a Worker by its credential, or (none yet) a new one with the registration token, or an employee's
     * computer with their binding code ({@code bindingHash}, {@code binding}: whose it becomes).
     */
    public record Caller(Worker known, String bindingHash, com.superagent.core.worker.WorkerBindingStore.Binding binding) {
        public Caller(Worker known) {
            this(known, null, null);
        }

        public boolean registering() {
            return known == null;
        }
    }

    private com.superagent.core.worker.WorkerBindingStore bindings; // null in tests: no personal Workers
    private PersonalWorkerSettings personal;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setPersonal(com.superagent.core.worker.WorkerBindingStore bindings, PersonalWorkerSettings personal) {
        this.bindings = bindings;
        this.personal = personal;
    }

    /** A binding code and until when it works: shown to the employee once; only its hash is kept. */
    public record BindingCode(String code, Instant expiresAt) {
    }

    /**
     * A new binding code for employee {@code userId}'s own computer to register with as their personal Worker; refused
     * while the company doesn't allow personal Workers.
     */
    public BindingCode newBindingCode(String userId) {
        if (bindings == null || personal == null || !personal.allowed()) {
            throw new ForbiddenException("公司还没有允许员工接入自己的电脑（管理员在 系统设置 → 公司 里开启）");
        }
        String code = secret(BINDING);
        Instant until = Instant.now().plus(BINDING_LIFE);
        bindings.add(hash(code), userId, until);
        return new BindingCode(code, until);
    }

    /** Employee {@code userId}'s own computers in this company. */
    public List<Worker> mine(String userId) {
        return store.ownedBy(TenantContext.require(), userId);
    }

    /** Employee {@code userId} removes one of their computers: its credential stops working, it's disconnected now. */
    public void removeMine(String userId, String id) {
        revokeNow(mine(userId, id).id());
    }

    private Worker mine(String userId, String id) {
        return store.find(id).filter(Worker::personal)
                .filter(x -> TenantContext.require().equals(x.companyId()) && userId.equals(x.ownerId()))
                .orElseThrow(() -> new NotFoundException("没有这台电脑：" + id));
    }

    /**
     * Its owner's choices for an employee's own computer (v0.4 §7): {@code idleOnly}, take work only while it's idle;
     * {@code maxRuns}, at most this many at once (null: as many as it says it can); {@code reviewModel}, the model a
     * review there runs on (null: one picked unlike the work's).
     */
    public record PersonalOptions(boolean idleOnly, Integer maxRuns, String reviewModel) {
        static final PersonalOptions NONE = new PersonalOptions(false, null, null);

        public PersonalOptions(boolean idleOnly, Integer maxRuns) {
            this(idleOnly, maxRuns, null);
        }
    }

    public PersonalOptions options(String workerId) {
        return options(store, workerId);
    }

    static PersonalOptions options(WorkerStore store, String workerId) {
        return store.options(workerId).map(j -> {
            try {
                return JSON.readValue(j, PersonalOptions.class);
            } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
                return PersonalOptions.NONE;
            }
        }).orElse(PersonalOptions.NONE);
    }

    /** {@code userId} sets their computer's options; its room for runs follows at once. */
    public PersonalOptions setMyOptions(String userId, String id, PersonalOptions options) {
        Worker w = mine(userId, id);
        if (options.maxRuns() != null && (options.maxRuns() < 1 || options.maxRuns() > 64)) {
            throw new IllegalArgumentException("同时最多跑几个要在 1 到 64 之间");
        }
        if (options.reviewModel() != null && !options.reviewModel().isBlank()
                && !WorkspacePlacement.modelsOn(w).contains(options.reviewModel().strip())) {
            throw new IllegalArgumentException("这台电脑上的账号没有这个模型：" + options.reviewModel());
        }
        if (options.reviewModel() != null && options.reviewModel().isBlank()) {
            options = new PersonalOptions(options.idleOnly(), options.maxRuns(), null);
        }
        try {
            store.setOptions(w.id(), JSON.writeValueAsString(options));
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
        int said = reportedCapacity(w);
        store.registered(w.id(), w.name(), w.isolation(), capped(w.id(), said), w.version(), w.info(),
                w.lastSeenAt() == null ? Instant.now() : w.lastSeenAt());
        return options;
    }

    /** The room it says it has, no more than its owner lets it take. */
    private int capped(String id, int said) {
        Integer max = options(id).maxRuns();
        return max == null ? said : Math.min(said, max);
    }

    private int reportedCapacity(Worker w) {
        try {
            com.fasterxml.jackson.databind.JsonNode info = JSON.readTree(w.info() == null ? "{}" : w.info());
            return info.path("capacity").canConvertToInt() && info.path("capacity").asInt() > 0 ? info.path("capacity").asInt()
                    : w.capacity();
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            return w.capacity();
        }
    }

    /** An employee left (v0.4 §7: disabled or deleted): their computers no longer connect. */
    public void revokeOwnedBy(String companyId, String userId) {
        store.ownedBy(companyId, userId).stream().filter(w -> w.state() != Worker.State.REVOKED).forEach(w -> revokeNow(w.id()));
    }

    /** Uses up the binding code a computer registers with: false when another used it first. */
    boolean claim(Caller caller) {
        return caller.bindingHash() == null || (bindings != null && bindings.take(caller.bindingHash()));
    }

    /** A Worker just registered, and its credential: the only time it's seen; only its hash is kept. */
    public record Registered(Worker worker, String credential) {
    }

    /** Who a connecting secret is: a Worker not revoked, or a new one when it's the current registration token. */
    public Optional<Caller> authenticate(String secret) {
        if (secret == null) {
            return Optional.empty();
        }
        if (secret.startsWith(CREDENTIAL)) {
            return store.byCredentialHash(hash(secret)).filter(w -> w.state() != Worker.State.REVOKED).map(Caller::new);
        }
        if (secret.startsWith(BINDING)) {
            if (bindings == null) {
                return Optional.empty();
            }
            String h = hash(secret);
            return bindings.find(h, Instant.now())
                    .filter(b -> personal != null && TenantContext.call(b.companyId(), personal::allowed))
                    .map(b -> new Caller(null, h, b));
        }
        if (secret.startsWith(REGISTRATION)) {
            byte[] given = hash(secret).getBytes(StandardCharsets.US_ASCII);
            return store.registrationTokenHash()
                    .filter(h -> MessageDigest.isEqual(h.getBytes(StandardCharsets.US_ASCII), given))
                    .map(h -> new Caller(null));
        }
        return Optional.empty();
    }

    /** A new registration token, replacing the one before (Workers registered with it keep their credentials). */
    public String newRegistrationToken(String createdBy) {
        requireOperator();
        String token = secret(REGISTRATION);
        store.setRegistrationToken(hash(token), createdBy, Instant.now());
        return token;
    }

    /** When the registration token in use was made; empty when none has been. */
    public Optional<Instant> registrationTokenCreatedAt() {
        requireOperator();
        return store.registrationTokenCreatedAt();
    }

    /** The record of the Worker the control plane starts itself (single-machine installs): always the same one. */
    public static final String EMBEDDED = "embedded";

    /**
     * A new credential for the embedded Worker, made on every start of it (no registration token: v0.4 §2); its record
     * is made the first time. Empty when the operator revoked it.
     */
    public Optional<String> embeddedCredential() {
        Optional<Worker> known = store.find(EMBEDDED);
        if (known.filter(w -> w.state() == Worker.State.REVOKED).isPresent()) {
            return Optional.empty();
        }
        String credential = secret(CREDENTIAL);
        if (known.isPresent()) {
            store.setCredential(EMBEDDED, hash(credential));
        } else {
            Instant now = Instant.now();
            store.create(new Worker(EMBEDDED, Worker.Kind.SHARED, "内置 Worker", "none", 1, Worker.State.LOST, null, "{}",
                    now, now), hash(credential));
        }
        return Optional.of(credential);
    }

    /** A Worker connecting for the first time: its record, and the credential it connects with from now on. */
    Registered register(String name, Map<String, Object> info, String version) {
        return register(name, info, version, new Caller(null));
    }

    /** {@link #register(String, Map, String)} as {@code caller}: with a binding code, the employee's personal Worker. */
    Registered register(String name, Map<String, Object> info, String version, Caller caller) {
        String credential = secret(CREDENTIAL);
        Instant now = Instant.now();
        var b = caller.binding();
        Worker w = new Worker(UUID.randomUUID().toString(), b == null ? Worker.Kind.SHARED : Worker.Kind.PERSONAL, name(name),
                isolation(info), capacity(info), Worker.State.ONLINE, version, json(info), now, now,
                b == null ? null : b.companyId(), b == null ? null : b.userId());
        store.create(w, hash(credential));
        return new Registered(w, credential);
    }

    /** A known Worker registered again: what it says now; online again unless it's draining. */
    Worker registered(Worker w, String name, Map<String, Object> info, String version) {
        store.registered(w.id(), name(name), isolation(info), capped(w.id(), capacity(info)), version, json(info), Instant.now());
        if (w.state() == Worker.State.LOST) {
            store.setState(w.id(), Worker.State.ONLINE);
        }
        return store.find(w.id()).orElseThrow(() -> new NotFoundException("no such Worker: " + w.id()));
    }

    void seen(String id) {
        store.seen(id, Instant.now());
    }

    /** Not connected any more (unless it was draining or revoked, which it stays). */
    void lost(String id) {
        store.find(id).filter(w -> w.state() == Worker.State.ONLINE).ifPresent(w -> store.setState(id, Worker.State.LOST));
    }

    public List<Worker> list() {
        requireOperator();
        return store.list();
    }

    /** Takes no new work; what it runs goes on. */
    public void drain(String id) {
        require(id);
        store.setState(id, Worker.State.DRAINING);
    }

    /** A draining Worker takes work again: online if it's connected, else lost until it is. */
    public void resume(String id) {
        require(id);
        if (store.find(id).orElseThrow().state() == Worker.State.DRAINING) {
            store.setState(id, registry.online().contains(id) ? Worker.State.ONLINE : Worker.State.LOST);
        }
    }

    /** Its credential stops working, and it's disconnected now. */
    public void revoke(String id) {
        require(id);
        revokeNow(id);
    }

    private void revokeNow(String id) {
        store.setState(id, Worker.State.REVOKED);
        registry.disconnect(id);
    }

    private void require(String id) {
        requireOperator();
        if (store.find(id).isEmpty()) {
            throw new NotFoundException("no such Worker: " + id);
        }
    }

    private static void requireOperator() {
        if (!Company.DEFAULT_ID.equals(TenantContext.require())) {
            throw new ForbiddenException("执行机器是平台的资源，由平台运营方管理");
        }
    }

    private static String name(String name) {
        String n = name == null ? "" : name.strip();
        return n.isEmpty() ? "worker" : n.length() > 128 ? n.substring(0, 128) : n;
    }

    /** How its runs are kept apart, as it reported (before 1.7: bubblewrap when its sandbox was on), else none. */
    private static String isolation(Map<String, Object> info) {
        if (info.get("isolation") instanceof String s && !s.isBlank()) {
            return s.length() > 32 ? s.substring(0, 32) : s;
        }
        return Boolean.TRUE.equals(info.get("sandbox")) ? "bwrap" : "none";
    }

    /** How many runs it takes at once, as it reported; 0 when it didn't say. */
    private static int capacity(Map<String, Object> info) {
        return info.get("capacity") instanceof Number n ? Math.max(0, n.intValue()) : 0;
    }

    private static String json(Map<String, Object> info) {
        try {
            return JSON.writeValueAsString(new LinkedHashMap<>(info));
        } catch (JsonProcessingException e) {
            return null;
        }
    }

    private static String secret(String prefix) {
        byte[] secret = new byte[32];
        RANDOM.nextBytes(secret);
        return prefix + Base64.getUrlEncoder().withoutPadding().encodeToString(secret);
    }

    static String hash(String token) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
