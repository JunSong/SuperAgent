package com.superagent.platform.provider;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.superagent.api.provider.CatalogEntryDto;
import com.superagent.api.provider.ProviderDto;
import com.superagent.api.provider.ProviderModelDto;
import com.superagent.core.provider.ModelCliSetting;
import com.superagent.core.provider.ModelProvider;
import com.superagent.core.provider.ModelProviderStore;
import com.superagent.core.provider.ProviderCatalog;
import com.superagent.core.settings.SystemSettingStore;
import com.superagent.core.tenant.TenantContext;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.UnaryOperator;

/**
 * The model-vendor CLIs the runtime calls. They're installed on the Workers by the platform (v0.4 §7), not from
 * here: what's shown is what the machine a company's runs use reports. Status and model lists are refreshed by
 * {@link ProviderStatusChecker}.
 *
 * <p>Two refreshes write the same row on different threads (status, model list), so every write goes through
 * {@link #update}: re-read the current row and save under one lock, so none overwrites another's columns.
 */
@Service
public class ProviderService {

    private static final Logger log = LoggerFactory.getLogger(ProviderService.class);
    private static final TypeReference<List<ProviderModelDto>> MODEL_LIST = new TypeReference<>() { };

    static final String UNSUPPORTED = "unsupported";
    static final String NOT_INSTALLED = "not_installed";
    static final String NO_AUTH = "no_auth";
    static final String OK = "ok";
    /** An install-only CLI that is on this machine (nothing runs on it yet). */
    static final String INSTALLED = "installed";

    private final ModelProviderStore store;
    private final ProviderProbe probe;
    private final ProviderModelFetcher modelFetcher;
    private final ProviderInferenceProbe inferenceProbe;
    private final CredentialService credentials; // null in tests: everything uses the server's environment
    private SystemSettingStore settings;
    // Stored model lists carry per-model probe timestamps (Instant).
    private final ObjectMapper mapper = new ObjectMapper().registerModule(new JavaTimeModule());
    private final Object writeLock = new Object();
    /** Source label of the last model fetch per provider; in memory only, refilled by the next fetch. */
    /** CLI key → when its login was last asked of the machine, and the answer: the probe spawns the CLI. */
    private final Map<String, LoginProbe> loginProbes = new ConcurrentHashMap<>();
    private static final java.time.Duration LOGIN_PROBE_TTL = java.time.Duration.ofSeconds(30);

    private record LoginProbe(Instant at, boolean loggedIn) {
    }
    private final ExecutorService lookup = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "provider-lookup");
        t.setDaemon(true);
        return t;
    });

    public ProviderService(ModelProviderStore store, ProviderProbe probe, ProviderModelFetcher modelFetcher,
                           ProviderInferenceProbe inferenceProbe, CredentialService credentials) {
        this.store = store;
        this.probe = probe;
        this.modelFetcher = modelFetcher;
        this.inferenceProbe = inferenceProbe;
        this.credentials = credentials;
        if (credentials != null) {
            // A switch to another endpoint can change which models answer: re-check them against it.
            // Only when the entry actually changed (the first one seen is startup, which the checker sweeps anyway):
            // a model check is one inference per model.
            Map<String, String> seen = new java.util.concurrent.ConcurrentHashMap<>(); // company + "/" + CLI key
            credentials.onSwitch("models", key -> {
                if (!credentials.canChoose(key)) {
                    store.findByKey(key).ifPresent(this::markModelsUnavailable); // old successful probes no longer apply
                    return;
                }
                String now = endpointOf(credentials.current(key));
                String before = seen.put(TenantContext.require() + "/" + key, now);
                // The first event per CLI is usually startup, except a CLI's first key: its list is still empty.
                boolean firstKey = before == null && store.findByKey(key)
                        .map(p -> parseModels(p.modelsJson()).isEmpty()).orElse(false);
                if (!firstKey && (before == null || before.equals(now))) {
                    return;
                }
                store.findByKey(key).ifPresent(p -> lookup.execute(TenantContext.wrap(() -> {
                    refreshModels(p);
                    store.findById(p.id()).ifPresent(x -> refreshInference(x, true)); // another endpoint: check them all
                })));
            });
        }
    }

    /** The configured models stay visible, but a probe made with a now-deleted key must never keep them routable. */
    ModelProvider markModelsUnavailable(ModelProvider provider) {
        return update(provider, cur -> cur.withModelsJson(toJson(parseModels(cur.modelsJson()).stream()
                .map(m -> m.checked(false, "没有可用的 API Key", Instant.now())).toList())));
    }

    /** Read-only local logins the built-in company has explicitly enabled. */
    public java.util.List<LocalLogin> localLogins() {
        java.util.List<LocalLogin> out = new java.util.ArrayList<>();
        ProviderCatalog.find("codex").filter(e -> credentials != null && credentials.allowsCliLogin(e.key()))
                .map(e -> new LocalLogin(e.key(), machineLogin(e, false))).ifPresent(out::add);
        // Doubao's login is its only credential: the entry appears once the provider is on, and the account's
        // runs then ride it.
        if (credentials != null && credentials.allowsCliLogin("doubao")
                && store.findByKey("doubao").map(ModelProvider::enabled).orElse(false)) {
            ProviderCatalog.find("doubao")
                    .ifPresent(e -> out.add(new LocalLogin(e.key(), machineLogin(e, false))));
        }
        return out;
    }

    public record LocalLogin(String cli, boolean loggedIn) {
    }

    /** The last catalogue and inference results obtained through the read-only local Codex subscription login. */
    public java.util.List<LocalLoginModel> localLoginModels() {
        return localLoginModels("codex");
    }

    /** As {@link #localLoginModels()} for another login-driven CLI (Doubao's account catalogue, e.g.). */
    public java.util.List<LocalLoginModel> localLoginModels(String cli) {
        return store.findByKey(cli).map(p -> parseModels(p.modelsJson()).stream()
                .map(m -> new LocalLoginModel(m.id(), m.inferStatus(), m.inferError())).toList())
                .orElse(java.util.List.of());
    }

    public record LocalLoginModel(String id, String status, String error) {
    }

    /**
     * Re-reads Codex's catalogue through its subscription login. This is deliberately synchronous: callers that are
     * about to offer or bulk-add models must not use the catalogue or successful probes left by a removed API key.
     */
    public void refreshLocalLoginModelsNow() {
        ProviderCatalog.find("codex")
                .filter(e -> credentials != null && credentials.allowsCliLogin(e.key()) && machineLogin(e, false))
                .flatMap(e -> store.findByKey(e.key()))
                .ifPresent(p -> {
                    ModelProvider refreshed = refreshModels(p);
                    // "Add all runnable" needs a verdict now, not a later background result. Force every model,
                    // including an id that happened to have been checked through a former API key.
                    refreshInference(refreshed, true);
                });
    }

    /** Startup may precede Worker registration. Return false until its Codex login can actually be checked. */
    boolean refreshLocalLoginWhenReady() {
        if (credentials == null || !credentials.allowsCliLogin("codex")) return true;
        var provider = store.findByKey("codex");
        if (provider.isEmpty() || !provider.get().enabled()) return true;
        try {
            if (!probe.codexLoggedIn()) return false;
        } catch (ProbeUnreachableException e) {
            return false;
        }
        loginProbes.put("codex", new LoginProbe(Instant.now(), true));
        ModelProvider refreshed = refreshModels(provider.get(), false);
        if (refreshed.modelsError() != null || checking.containsKey(refreshed.id())) return false;
        return refreshInference(refreshed, true);
    }

    /**
     * Refreshes every enabled CLI's catalogue and re-checks every listed model before a UI offers them for use.
     * This is intentionally synchronous for an explicit Models-page refresh / bulk-add request: stale successes from
     * an earlier key must not make a model appear runnable.
     */
    public void refreshRunnableModelsNow() {
        for (ModelProvider provider : store.list()) {
            if (!provider.enabled()) {
                continue;
            }
            try {
                ModelProvider refreshed = refreshModels(provider);
                refreshInference(refreshed, true);
            } catch (RuntimeException e) {
                log.warn("provider {} model refresh failed: {}", provider.providerKey(), e.getMessage());
            }
        }
    }

    /**
     * What a run on this choice reaches: the entry, and its address and key. Editing the entry in use (a fixed
     * address, a new token) keeps its id but can change every model's answer, so it counts as a switch.
     */
    private static String endpointOf(CredentialService.Choice choice) {
        var c = choice.credential();
        return c == null ? choice.id()
                : choice.id() + "|" + c.baseUrl() + "|"
                        + (c.apiKey() == null ? "" : com.superagent.core.provider.ProviderCredential.hash(c.apiKey()));
    }

    /**
     * Whether this company can authenticate this CLI with a key of its own. A status check: never throws (another
     * company with no key yet is simply "no auth", not an error).
     */
    private boolean hasKey(String providerKey) {
        return credentials != null && credentials.hasOwnKey(providerKey);
    }

    /**
     * Whether this company can actually call {@code providerKey}: own API key, or (when enabled) Codex CLI login.
     * Model routing uses this so users are not assigned a CLI that will fail for want of credentials.
     * When no credential store is wired (unit tests), returns true so probe-only fixtures keep working.
     */
    public boolean canAuthenticate(String providerKey) {
        if (providerKey == null || providerKey.isBlank()) {
            return false;
        }
        if (credentials == null) {
            return true;
        }
        if (hasKey(providerKey)) {
            return true;
        }
        return ProviderCatalog.find(providerKey).map(e -> machineLogin(e, true)).orElse(false);
    }

    /**
     * Without a key store (tests), the machine's own CLI login stands in. The login probe runs the CLI, so routing
     * ({@code cached}) reuses an answer up to {@link #LOGIN_PROBE_TTL} old; a status refresh asks afresh.
     */
    private boolean machineLogin(ProviderCatalog.Entry entry, boolean cached) {
        if (credentials != null && credentials.allowsCliLogin(entry.key())) {
            return loginProbe(entry.key(), cached);
        }
        return credentials == null && probe.looksAuthenticated(entry);
    }

    private boolean loginProbe(String key, boolean cached) {
        Instant now = Instant.now();
        LoginProbe known = loginProbes.get(key);
        if (cached && known != null && known.at().plus(LOGIN_PROBE_TTL).isAfter(now)) {
            return known.loggedIn();
        }
        boolean in;
        try {
            in = "claude".equals(key) ? probe.claudeLoggedIn()
                    : "doubao".equals(key) ? probe.doubaoLoggedIn()
                    : probe.codexLoggedIn();
        } catch (ProbeUnreachableException e) {
            // Nothing to ask now: the last answer stands, else what the last check saved; asked again next time.
            return known != null ? known.loggedIn()
                    : store.findByKey(key).map(p -> OK.equals(p.status())).orElse(false);
        }
        loginProbes.put(key, new LoginProbe(now, in));
        return in;
    }

    /** The endpoint/key runs on this CLI use now (null = the server's environment / CLI login). */
    private com.superagent.core.chat.RunCredential currentCredential(String providerKey) {
        return credentials == null ? null : credentials.current(providerKey).credential();
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setSettings(SystemSettingStore settings) {
        this.settings = settings;
    }

    public List<ProviderDto> list() {
        seedSupported();
        // CLI enablement is no longer a switch on this page: a supported CLI is simply available.
        store.list().stream()
                .filter(p -> !p.enabled())
                .filter(p -> com.superagent.core.provider.ProviderCatalog.find(p.providerKey())
                        .map(com.superagent.core.provider.ProviderCatalog.Entry::supported).orElse(false))
                .forEach(p -> store.save(p.withEnabled(true)));
        return store.list().stream().map(this::toDto).toList();
    }

    /**
     * Every CLI the platform supports is on the page from the start: there is nothing to "add" before a key can be
     * configured. Rows only carry the catalogue's initial state; the checker fills in versions and models as it goes.
     */
    private void seedSupported() {
        List<ModelProvider> created = new java.util.ArrayList<>();
        for (ProviderCatalog.Entry entry : ProviderCatalog.all()) {
            if (!entry.supported() || store.findByKey(entry.key()).isPresent()) {
                continue;
            }
            Instant now = Instant.now();
            ModelProvider p = new ModelProvider(UUID.randomUUID().toString(), entry.key(), true, false, false, null, null,
                    entry.installable() ? NOT_INSTALLED : UNSUPPORTED, null, null, null, null, null, now, now);
            store.save(p);
            created.add(p);
        }
        if (!created.isEmpty()) {
            // Like a CLI added by hand: its version shows up now, not at the next sweep.
            lookup.execute(TenantContext.wrap(() -> created.forEach(this::refreshLocal)));
        }
    }

    public ProviderDto detail(String id) {
        return toDto(require(id));
    }

    /** The stored model list for a catalogue key, or empty when that CLI isn't managed / not fetched yet. */
    public List<ProviderModelDto> storedModels(String key) {
        return store.findByKey(key).map(p -> parseModels(p.modelsJson())).orElse(List.of());
    }

    /** Whether this CLI's binary is installed on the machine. */
    public boolean installed(String key) {
        return store.findByKey(key).map(ModelProvider::installed).orElse(false);
    }

    /** Whether this CLI is enabled for new model selection and background checks. */
    public boolean enabled(String key) {
        return store.findByKey(key).map(ModelProvider::enabled).orElse(false);
    }

    /** Whether the last background probe saw {@code modelId} (under CLI {@code key}) complete an inference. */
    public boolean canInfer(String key, String modelId) {
        return storedModels(key).stream().anyMatch(m -> m.id().equals(modelId) && m.canInfer());
    }

    /**
     * Which managed CLI should run {@code modelId}: one whose probe saw it answer, preferring a CLI
     * that lists it natively (a gateway can list another vendor's model under Claude too).
     */
    public Optional<String> cliFor(String modelId) {
        if (modelId == null) {
            return Optional.empty();
        }
        Optional<String> any = Optional.empty();
        for (ModelProvider p : store.list()) {
            if (!p.enabled()) {
                continue;
            }
            for (ProviderModelDto m : parseModels(p.modelsJson())) {
                if (m.id().equals(modelId) && m.canInfer()) {
                    if (m.nativeModel()) {
                        return Optional.of(p.providerKey());
                    }
                    any = any.or(() -> Optional.of(p.providerKey()));
                }
            }
        }
        return any;
    }

    public List<CatalogEntryDto> catalog() {
        Set<String> added = ConcurrentHashMap.newKeySet();
        store.list().forEach(p -> added.add(p.providerKey()));
        return ProviderCatalog.all().stream()
                .map(e -> new CatalogEntryDto(e.key(), e.name(), e.supported(), e.installable(), e.preview(),
                        added.contains(e.key())))
                .toList();
    }

    public ProviderDto add(String key) {
        ProviderCatalog.Entry entry = ProviderCatalog.find(key)
                .orElseThrow(() -> new IllegalArgumentException("Unknown provider: " + key));
        if (store.findByKey(key).isPresent()) {
            throw new ProviderAlreadyAddedException(key);
        }
        Instant now = Instant.now();
        ModelProvider p = new ModelProvider(UUID.randomUUID().toString(), key, true, false, false, null, null,
                entry.installable() ? NOT_INSTALLED : UNSUPPORTED, null, null, null, null, null, now, now);
        store.save(p);
        ModelProvider refreshed = entry.installable() ? refreshLocal(p) : p;
        if (entry.installable()) {
            // Network lookups off the request thread, so version and models show up without waiting for the slow cadence.
            lookup.execute(TenantContext.wrap(() -> {
                refreshLocal(p);
                refreshModels(p);
                refreshInference(p, true); // so a newly added CLI's models get a status without waiting a full cycle
            }));
        }
        return toDto(refreshed);
    }

    public void remove(String id) {
        require(id);
        store.delete(id);
    }

    public ProviderDto setEnabled(String id, boolean enabled) {
        ModelProvider p = require(id);
        if (!enabled) {
            rejectDisableWhenDefaultOrBackupUses(p);
        }
        return toDto(update(p, cur -> cur.enabled() == enabled ? cur : cur.withEnabled(enabled)));
    }

    /**
     * Re-lists every installed CLI's models in the background: an API key was added, replaced or removed, so which
     * models those CLIs can reach may have changed with it. Runs on the lookup thread, never on the caller's.
     */
    public void refreshModelsInBackground() {
        List<ModelProvider> all = store.list();
        lookup.execute(TenantContext.wrap(() -> all.forEach(p -> {
            try {
                refreshModels(p);
            } catch (RuntimeException e) {
                log.warn("re-listing models for {} failed: {}", p.providerKey(), e.getMessage());
            }
        })));
    }

    /**
     * Re-fetches a CLI's model list, then forces an inference check of every returned model in the background.
     * Refresh remains responsive even for a large catalogue; the UI polls the two-state Healthy / Failing result.
     */
    public ProviderDto refreshModelsNow(String id) {
        ModelProvider refreshed = refreshModels(require(id), false);
        lookup.execute(TenantContext.wrap(() -> store.findById(id).ifPresent(x -> refreshInference(x, true))));
        return toDto(refreshed);
    }

    /** The catalogue key of a provider row (the key pool is per CLI). */
    public String keyOf(String id) {
        return require(id).providerKey();
    }

    // --- refreshes (driven by ProviderStatusChecker) ---

    /**
     * Cheap probe, on the machine the CLI's runs use (here or a Worker): installed, version, auth signal. Skips
     * entries mid-install. An install-only CLI
     * has no auth to check (nothing runs on it): it's just installed, or due an upgrade.
     */
    ModelProvider refreshLocal(ModelProvider p) {
        if (!p.enabled()) {
            return p;
        }
        ProviderCatalog.Entry entry = entryOf(p);
        if (!entry.installable()) {
            return p;
        }
        // Probe outside the lock (it runs a process); only the read-modify-write is serialized.
        Optional<ProviderProbe.Installed> seen = probe.inspect(entry);
        if (seen.isEmpty()) {
            return p; // the machine its runs use isn't there now: what was last seen stands
        }
        boolean installed = seen.get().installed();
        String version = seen.get().version();
        boolean auth = installed && entry.supported() && (hasKey(entry.key()) || machineLogin(entry, false));
        return update(p, cur -> {
            if (entry.supported() && version != null && cur.currentVersion() != null
                    && !version.equals(cur.currentVersion())) {
                // Another CLI version may run what the last one couldn't: its failing models get checked now,
                // not at their backed-off time. The ones that answered keep their result.
                log.info("provider {}: {} -> {}, re-checking its failing models", entry.key(), cur.currentVersion(), version);
                lookup.execute(TenantContext.wrap(() -> store.findById(cur.id())
                        .ifPresent(x -> sweepDue(x, m -> !m.canInfer(), null, null))));
            }
            String status = !installed ? NOT_INSTALLED
                    : !entry.supported() ? INSTALLED
                    : !auth ? NO_AUTH
                    : OK;
            return cur.withStatus(installed, auth, version, cur.latestVersion(), status);
        });
    }

    /** Fetches the model list from the CLI / its credentials. A failure keeps the last good list and records why. */
    ModelProvider refreshModels(ModelProvider p) {
        return refreshModels(p, true);
    }

    /** {@code checkNewModels}: normal background listing checks only newly found models; manual Refresh checks all. */
    private ModelProvider refreshModels(ModelProvider p, boolean checkNewModels) {
        if (!p.enabled()) {
            return p;
        }
        ProviderCatalog.Entry entry = entryOf(p);
        if (!entry.supported()) {
            return p;
        }
        // A company with no key of its own (and no right to the machine's login) has nothing to list models with yet.
        if (credentials != null && !canAuthenticate(entry.key())) {
            return markModelsUnavailable(p);
        }
        String json;
        String error;
        String source = null;
        List<ProviderModelDto> fetched;
        try {
            ProviderModelFetcher.Result result = modelFetcher.fetch(entry.key(), currentCredential(entry.key()));
            fetched = ownModels(entry.key(), result.models());
            error = null;
            source = result.source();
        } catch (IOException e) {
            fetched = null;
            error = e.getMessage();
            // The cause is the CLI's own words, which a friendlier message on top would otherwise hide from the log.
            log.warn("provider {} model list fetch failed: {}{}", entry.key(), e.getMessage(),
                    e.getCause() == null ? "" : " (cause: " + e.getCause().getMessage() + ")");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return p;
        }
        List<ProviderModelDto> newList = fetched;
        String newError = error;
        String newSource = source;
        java.util.concurrent.atomic.AtomicBoolean added = new java.util.concurrent.atomic.AtomicBoolean();
        ModelProvider saved = update(p, cur -> {
            List<ProviderModelDto> before = parseModels(cur.modelsJson());
            if (newList != null && !before.isEmpty()) {
                Set<String> known = new java.util.HashSet<>();
                before.forEach(m -> known.add(m.id()));
                added.set(newList.stream().anyMatch(m -> !known.contains(m.id())));
            }
            boolean empty = newList != null && newList.isEmpty() && !before.isEmpty();
            return cur.withModels(
                    newList == null ? null
                            : empty ? toJson(before) // the endpoint listed nothing: keep what we had
                            : toJson(keepInference(newList, before)),
                    empty ? "端点没有返回模型列表，保留了上一次的列表" : newError, newSource);
        });
        if (checkNewModels && added.get()) {
            // A model that appeared is offered to routing only once checked: now, not at the next hourly sweep.
            // (An empty list before is a first listing, which the add / key-switch paths check in full.)
            lookup.execute(TenantContext.wrap(() -> store.findById(p.id()).ifPresent(this::refreshInference)));
        }
        return saved;
    }

    /**
     * A shared gateway lists its whole catalog on every endpoint, whichever protocol was asked. Keep the models this
     * CLI can run; ids no vendor owns stay (they may be aliases), and an id another CLI owns would fail here anyway
     * (e.g. deepseek-r1 asked over the Anthropic Messages API answers "MESSAGES_API not supported").
     */
    private static List<ProviderModelDto> ownModels(String cli, List<ProviderModelDto> models) {
        // CodeBuddy is a multi-vendor harness: its catalogue (glm / kimi / minimax / deepseek …) is entirely its own,
        // even though those ids are owned by other vendor CLIs elsewhere on the Models page.
        if ("codebuddy".equals(cli)) {
            return models;
        }
        return models.stream().filter(m -> {
            String native_ = com.superagent.platform.apikey.ApiKeyService.nativeCli(m.id());
            return native_.equals(cli) || "opencode".equals(native_);
        }).toList();
    }

    /** A model that answered a real run within this long isn't written again: a turn mustn't cost a write each. */
    private static final java.time.Duration ANSWERED_REWRITE = java.time.Duration.ofHours(1);
    /** A real-run failure re-checks the model only if its last check is older than this: failures come in bursts. */
    private static final java.time.Duration FAILURE_RECHECK_GAP = java.time.Duration.ofMinutes(10);

    /**
     * A real run on {@code cli} got an answer from {@code model}: that is the check, done for free, so the sweep
     * leaves the model alone for another day. A model the list doesn't carry under that id is left as it is.
     */
    public void answered(String cli, String model) {
        if (cli == null || model == null) {
            return;
        }
        Instant now = Instant.now();
        store.findByKey(cli).filter(ModelProvider::enabled).ifPresent(p -> {
            boolean stale = parseModels(p.modelsJson()).stream().anyMatch(m -> m.id().equals(model)
                    && (!m.canInfer() || m.inferCheckedAt() == null || m.inferCheckedAt().plus(ANSWERED_REWRITE).isBefore(now)));
            if (stale) {
                update(p, cur -> cur.withModelsJson(toJson(parseModels(cur.modelsJson()).stream()
                        .map(m -> m.id().equals(model) ? m.checked(true, null, now) : m).toList())));
            }
        });
    }

    /**
     * A real run on {@code model} failed. One failed turn may be the prompt or a timeout, not the model, so this
     * doesn't mark it failing: it checks that model soon, and the check decides.
     */
    public void verifySoon(String cli, String model) {
        if (cli == null || model == null) {
            return;
        }
        lookup.execute(TenantContext.wrap(() -> store.findByKey(cli).filter(ModelProvider::enabled).ifPresent(p -> {
            Instant now = Instant.now();
            sweepDue(p, m -> m.id().equals(model)
                    && (m.inferCheckedAt() == null || m.inferCheckedAt().plus(FAILURE_RECHECK_GAP).isBefore(now)), null, null);
        })));
    }

    /**
     * Probes every listed model with one real inference and records ok / error per model.
     * Probing runs outside the write lock (each check can take seconds); results are merged
     * by id into whatever list is current at write time, so a concurrent list refresh isn't lost.
     *
     * <p>A check that couldn't reach the API or the CLI's service says nothing about the model, so the model
     * keeps its last status: one network blip must not mark every model failed (and block chat) for an hour.
     * Returns false when some checks were unreachable, so the caller can retry soon.
     */
    /** The scheduled sweep (a restart included): only the models {@link #dueForSweep} says are due. */
    boolean refreshInference(ModelProvider p) {
        if (!p.enabled()) {
            return true;
        }
        if (!hasCheckCredential(p.providerKey())) return true;
        java.time.Duration healthy = healthyRecheck(entryOf(p).key());
        return sweepDue(p, m -> dueForSweep(m, Instant.now(), healthy),
                HEALTHY_RECHECK.minus(SWEEP_SLACK), FAILING_RECHECK.minus(SWEEP_SLACK));
    }

    /** How long a model that answered stays trusted: a week when checking it means running the CLI itself. */
    private java.time.Duration healthyRecheck(String providerKey) {
        return ProviderInferenceProbe.checksThroughCli(providerKey, checkCredential(providerKey))
                ? CLI_HEALTHY_RECHECK : HEALTHY_RECHECK;
    }

    /** {@code all}: every model (another endpoint, a new CLI); else as the scheduled sweep. */
    boolean refreshInference(ModelProvider p, boolean all) {
        if (!p.enabled()) {
            return true;
        }
        if (!hasCheckCredential(p.providerKey())) return true;
        // "Every model" doesn't look at when each was last checked: a clock set back meanwhile would skip some.
        return all ? sweepDue(p, m -> true, java.time.Duration.ZERO, java.time.Duration.ZERO) : refreshInference(p);
    }

    private boolean hasCheckCredential(String key) {
        return credentials == null || credentials.hasHealthyKey(key)
                || (credentials.allowsCliLogin(key) && ProviderCatalog.find(key)
                .map(entry -> machineLogin(entry, true)).orElse(false));
    }

    private com.superagent.core.chat.RunCredential checkCredential(String key) {
        // A signed-in local CLI must not inherit an enabled but failed legacy key.
        return credentials != null && !credentials.hasHealthyKey(key) ? null : currentCredential(key);
    }

    /** The Refresh button: a model checked in the last minute keeps its result, so clicking again re-checks nothing. */
    static final java.time.Duration MANUAL_RECHECK_AFTER = java.time.Duration.ofMinutes(1);

    /** A model that answered is checked again this long after: every check is a paid inference. */
    static final java.time.Duration HEALTHY_RECHECK = java.time.Duration.ofHours(24);
    /**
     * The same through a CLI run (a subscription login, CodeBuddy, MiniMax): each check carries the CLI's whole
     * prompt, some 20K tokens for a one-word answer, so a model that answered is trusted for a week. A real run
     * that fails still has it checked soon ({@link #verifySoon}).
     */
    static final java.time.Duration CLI_HEALTHY_RECHECK = java.time.Duration.ofDays(7);
    /** A failing model's first retry; each further failure doubles it, up to the healthy recheck. */
    static final java.time.Duration FAILING_RECHECK = java.time.Duration.ofHours(1);
    /** The sweep runs hourly, so a model due a little after one sweep is taken by it rather than an hour late. */
    private static final java.time.Duration SWEEP_SLACK = java.time.Duration.ofMinutes(10);

    static boolean dueForSweep(ProviderModelDto m, Instant now) {
        return dueForSweep(m, now, HEALTHY_RECHECK);
    }

    /**
     * Whether the scheduled sweep checks this model now: never checked, at once (a model nobody has checked isn't
     * offered to routing); one that answered, every {@code healthy}; a failing one backing off 1h, 2h, 4h … to that.
     */
    static boolean dueForSweep(ProviderModelDto m, Instant now, java.time.Duration healthy) {
        if (m.inferCheckedAt() == null || m.inferStatus() == null) {
            return true;
        }
        java.time.Duration wait = healthy;
        if (!m.canInfer()) {
            int doublings = Math.min(Math.max(m.inferFailures(), 1) - 1, 8); // 2^8 h > a week: capped below
            java.time.Duration backoff = FAILING_RECHECK.multipliedBy(1L << doublings);
            wait = backoff.compareTo(healthy) < 0 ? backoff : healthy;
        }
        return !m.inferCheckedAt().plus(wait.minus(SWEEP_SLACK)).isAfter(now);
    }
    private static final int PARALLEL_CHECKS = 6;
    /** Rounds running now, by provider id, and since when: one at a time per CLI, however they're asked for. */
    private final Map<String, Instant> checking = new java.util.concurrent.ConcurrentHashMap<>();
    private final ExecutorService checks = Executors.newFixedThreadPool(PARALLEL_CHECKS, r -> {
        Thread t = new Thread(r, "provider-check");
        t.setDaemon(true);
        return t;
    });

    /**
     * {@code speechOk} / {@code speechFailing}: how long the speech engines' results on this key stay fresh; null
     * leaves them out (a round about particular models).
     */
    private boolean sweepDue(ModelProvider p, java.util.function.Predicate<ProviderModelDto> due,
                             java.time.Duration speechOk, java.time.Duration speechFailing) {
        ProviderCatalog.Entry entry = entryOf(p);
        if (!entry.supported()) {
            return true;
        }
        // A no-op round (nothing due, no speech) must not take the per-CLI lock: refreshModelsNow queues a
        // MANUAL recheck that often finds every model still fresh, and holding the lock for that would make a
        // concurrent force recheck return "already running" (true) without probing.
        boolean needSpeech = speechProbes != null && speechOk != null;
        if (!needSpeech && parseModels(p.modelsJson()).stream().noneMatch(due)) {
            return true;
        }
        Instant started = Instant.now();
        if (checking.putIfAbsent(p.id(), started) != null) {
            log.info("provider {}: a model check is already running, not starting another", entry.key());
            return true;
        }
        try {
            return sweep(p, entry, due, speechOk, speechFailing);
        } finally {
            checking.remove(p.id());
        }
    }

    private boolean sweep(ModelProvider p, ProviderCatalog.Entry entry, java.util.function.Predicate<ProviderModelDto> due,
                          java.time.Duration speechOk, java.time.Duration speechFailing) {
        if (!hasCheckCredential(entry.key())) {
            return true; // neither an own key nor an enabled, logged-in local CLI can test these models
        }
        if (!ProviderInferenceProbe.API_CHECKABLE.contains(entry.key())) {
            return true; // 只做 API 探测：这个 CLI 没有可探测的 API 端点，不启动 CLI
        }
        if (speechProbes != null && speechOk != null) {
            speechProbes.check(entry.key(), speechOk, speechFailing); // the speech models on this key: subtitle tasks use what answers
        }
        Map<String, ProviderModelDto> results = new java.util.concurrent.ConcurrentHashMap<>();
        com.superagent.core.chat.RunCredential credential = checkCredential(entry.key());
        java.util.concurrent.atomic.AtomicInteger unreachableCount = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.atomic.AtomicReference<String> lastUnreachableRef = new java.util.concurrent.atomic.AtomicReference<>();
        List<ProviderModelDto> dueModels = parseModels(p.modelsJson()).stream().filter(due).toList();
        if (dueModels.isEmpty()) {
            return true;
        }
        log.info("provider {}: checking {} model(s)", entry.key(), dueModels.size());
        String company = TenantContext.require(); // the checks book their tokens to this company
        Map<String, String> saved = settings == null ? Map.of() : settings.all();
        List<java.util.concurrent.Callable<Void>> jobs = dueModels.stream().<java.util.concurrent.Callable<Void>>map(m -> () -> TenantContext.callChecked(company, () -> {
            // An override (learned or set by hand) changes which CLI this model is checked through, not where the
            // result is kept: it stays on the row that lists the model.
            String runningCli = configuredCli(saved, m.id());
            if (runningCli == null) {
                runningCli = entry.key();
            }
            try {
                com.superagent.core.chat.RunCredential runCredential = runningCli.equals(entry.key())
                        ? credential : currentCredential(runningCli);
                inferenceProbe.check(runningCli, m.id(), runCredential);
                results.put(m.id(), m.checked(true, null, Instant.now()));
            } catch (ProviderInferenceProbe.NotCheckableException skip) {
                // 只做 API 探测：这个 CLI 的模型不在这里检查（不启动 CLI）
            } catch (ProbeUnreachableException e) {
                unreachableCount.incrementAndGet();
                lastUnreachableRef.set(e.getMessage());
            } catch (IOException e) {
                String reason = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
                // A gateway may serve the model over the other protocol than its vendor's CLI speaks: try one
                // installed CLI that speaks the endpoint's protocol, and remember it when it answers.
                if (protocolMismatch(reason) && retryOnOtherProtocol(runningCli, m.id())) {
                    results.put(m.id(), m.checked(true, null, Instant.now()));
                } else {
                    results.put(m.id(), m.checked(false, reason, Instant.now()));
                }
            }
            return null;
        })).toList();
        try {
            checks.invokeAll(jobs);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return true;
        }
        int unreachable = unreachableCount.get();
        String lastUnreachable = lastUnreachableRef.get();
        if (unreachable > 0) {
            log.warn("provider {} inference check: {} models unreachable, kept their last status ({})",
                    entry.key(), unreachable, lastUnreachable);
        }
        if (!results.isEmpty()) {
            long failed = results.values().stream().filter(m -> !m.canInfer()).count();
            log.info("provider {} inference check: {}/{} models ok", entry.key(), results.size() - failed, results.size());
            update(p, cur -> cur.withModelsJson(toJson(keepInference(parseModels(cur.modelsJson()),
                    mergeChecked(parseModels(cur.modelsJson()), results)))));
        }
        return unreachable == 0;
    }

    /** A model's saved CLI override, or null when it still runs on its vendor's own. */
    private static String configuredCli(Map<String, String> saved, String modelId) {
        String cli = saved.get(ModelCliSetting.key(modelId));
        return cli == null || cli.isBlank() ? null : cli.strip();
    }

    /**
     * A gateway may serve a vendor's model over the other protocol than that vendor's CLI speaks. When the native
     * check says so explicitly, one installed CLI of the other protocol gets a try; if it answers, it is remembered
     * as the model's CLI, so runs use it too.
     */
    private boolean retryOnOtherProtocol(String nativeCli, String modelId) {
        String alt = alternateCli(nativeCli);
        if (alt == null) {
            return false;
        }
        try {
            inferenceProbe.check(alt, modelId, currentCredential(alt));
            rememberCli(modelId, alt);
            log.info("model {}: {} cannot run it (protocol), {} can; saved as its CLI", modelId, nativeCli, alt);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    /** The endpoint refused the API this CLI speaks (e.g. "does not support the required API: MESSAGES_API"). */
    private static boolean protocolMismatch(String reason) {
        if (reason == null) {
            return false;
        }
        String r = reason.toLowerCase(java.util.Locale.ROOT);
        return r.contains("does not support the required api")
                || r.contains("messages_api") || r.contains("chat_api") || r.contains("responses_api");
    }

    /** An installed CLI of the other protocol that can use the company's key. */
    private String alternateCli(String nativeCli) {
        return ProviderCatalog.find(nativeCli).map(entry -> {
            boolean anthropic = ProviderCatalog.ANTHROPIC.equals(entry.access().protocol());
            List<String> candidates = anthropic
                    ? List.of("codex", "kimi", "qwen", "grok")
                    : List.of("claude", "glm", "deepseek");
            for (String key : candidates) {
                if (key.equals(nativeCli)) {
                    continue;
                }
                boolean installed = store.findByKey(key).map(p -> p.installed() && p.enabled()).orElse(false);
                if (installed && (credentials == null || credentials.canChoose(key))) {
                    return key;
                }
            }
            return null;
        }).orElse(null);
    }

    private void rememberCli(String modelId, String cli) {
        if (settings == null) {
            return;
        }
        try {
            String key = ModelCliSetting.key(modelId);
            if (!cli.equals(settings.all().get(key))) {
                settings.put(key, cli);
            }
        } catch (RuntimeException e) {
            log.warn("cannot save the CLI for {}: {}", modelId, e.getMessage());
        }
    }

    /** The models' last results with this round's on top (a partial round keeps the others' results). */
    private static List<ProviderModelDto> mergeChecked(List<ProviderModelDto> current, Map<String, ProviderModelDto> fresh) {
        return current.stream().map(m -> fresh.getOrDefault(m.id(), m)).toList();
    }

    private SpeechProbes speechProbes; // null in tests

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setSpeechProbes(SpeechProbes speechProbes) {
        this.speechProbes = speechProbes;
    }

    private com.superagent.core.usage.UsageStore usageStore; // null in tests: no figure shown

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setUsageStore(com.superagent.core.usage.UsageStore usageStore) {
        this.usageStore = usageStore;
    }

    /** What this CLI's background checks used in the last day. */
    private long checkTokens24h(String providerKey) {
        if (usageStore == null) {
            return 0;
        }
        try {
            return usageStore.between(ProviderInferenceProbe.SYSTEM_USER, Instant.now().minus(java.time.Duration.ofDays(1)), Instant.now())
                    .stream().filter(r -> providerKey.equals(r.cli())).mapToLong(com.superagent.core.usage.UsageRecord::total).sum();
        } catch (RuntimeException e) {
            return 0;
        }
    }

    /** {@code models} with each one's probe result carried over from {@code previous} (matched by id). */
    private static List<ProviderModelDto> keepInference(List<ProviderModelDto> models, List<ProviderModelDto> previous) {
        Map<String, ProviderModelDto> byId = new HashMap<>();
        previous.forEach(m -> byId.put(m.id(), m));
        return models.stream().map(m -> {
            ProviderModelDto old = byId.get(m.id());
            return old == null ? m : m.withInferenceOf(old);
        }).toList();
    }

    String toJson(List<ProviderModelDto> models) {
        try {
            return mapper.writeValueAsString(models);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("cannot serialize model list", e);
        }
    }

    private ModelProvider update(ModelProvider p, UnaryOperator<ModelProvider> change) {
        synchronized (writeLock) {
            ModelProvider cur = store.findById(p.id()).orElse(null);
            if (cur == null) {
                return p; // removed meanwhile
            }
            ModelProvider next = change.apply(cur);
            if (next != cur) {
                store.save(next);
            }
            return next;
        }
    }

    private ModelProvider require(String id) {
        return store.findById(id).orElseThrow(() -> new ProviderNotFoundException(id));
    }

    private void rejectDisableWhenDefaultOrBackupUses(ModelProvider provider) {
        if (settings == null) {
            return;
        }
        Map<String, String> saved = settings.all();
        Set<String> configured = new java.util.LinkedHashSet<>();
        String defaultModel = saved.get("agent.default-model");
        if (defaultModel != null && !defaultModel.isBlank()) {
            configured.add(defaultModel.strip());
        }
        String backups = saved.get("agent.backup-models");
        if (backups != null) {
            Arrays.stream(backups.split(",")).map(String::strip).filter(s -> !s.isEmpty()).forEach(configured::add);
        }
        boolean used = parseModels(provider.modelsJson()).stream().map(ProviderModelDto::id).anyMatch(configured::contains);
        if (used) {
            throw new IllegalArgumentException("默认模型/备份模型在这个 CLI 上，先换掉再禁用");
        }
    }

    private static ProviderCatalog.Entry entryOf(ModelProvider p) {
        return ProviderCatalog.find(p.providerKey())
                .orElseThrow(() -> new IllegalStateException("Provider key no longer in catalogue: " + p.providerKey()));
    }

    List<ProviderModelDto> parseModels(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            return mapper.readValue(json, MODEL_LIST);
        } catch (JsonProcessingException e) {
            return List.of(); // unreadable stored list; the next refresh replaces it
        }
    }

    private ProviderDto toDto(ModelProvider p) {
        ProviderCatalog.Entry e = entryOf(p);
        return new ProviderDto(p.id(), e.key(), e.name(), e.cli(), p.enabled(), e.supported(), e.installable(), e.preview(),
                p.installed(), p.canInfer(), p.currentVersion(), p.status(),
                parseModels(p.modelsJson()), p.modelsSource(), p.modelsError(), p.modelsCheckedAt(),
                p.lastCheckedAt(), p.createdAt(), checking.get(p.id()), checkTokens24h(e.key()),
                TenantContext.current().map(id -> com.superagent.core.tenant.Company.DEFAULT_ID.equals(id)).orElse(false));
    }


    /**
     * Tests: returns once every background lookup queued so far has run. A round queued a moment ago may not have
     * started yet, so waiting on the visible check state alone can let the next check collide with it.
     */
    void awaitBackground() {
        try {
            lookup.submit(() -> { }).get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (java.util.concurrent.ExecutionException e) {
            throw new IllegalStateException(e);
        }
    }

    @PreDestroy
    void shutdown() {
        lookup.shutdownNow();
        checks.shutdownNow();
    }
}
