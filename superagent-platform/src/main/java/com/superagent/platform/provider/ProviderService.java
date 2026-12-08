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
 * Manages the model-vendor CLIs the runtime calls. Install/upgrade execute only the
 * command hard-coded in {@link ProviderCatalog} for that entry (never one from a
 * request), as argv without a shell, asynchronously; status and model lists are
 * refreshed by {@link ProviderStatusChecker}.
 *
 * <p>Three refreshes write the same row on different threads (local status, latest
 * version, model list), so every write goes through {@link #update}: re-read the
 * current row and save under one lock, so none overwrites another's columns.
 */
@Service
public class ProviderService {

    private static final Logger log = LoggerFactory.getLogger(ProviderService.class);
    private static final TypeReference<List<ProviderModelDto>> MODEL_LIST = new TypeReference<>() { };

    static final String UNSUPPORTED = "unsupported";
    static final String NOT_INSTALLED = "not_installed";
    static final String NO_AUTH = "no_auth";
    static final String OK = "ok";
    static final String NEEDS_UPGRADE = "needs_upgrade";
    static final String INSTALLING = "installing";
    /** An install-only CLI that is on this machine (nothing runs on it yet). */
    static final String INSTALLED = "installed";

    private final ModelProviderStore store;
    private final ProviderProbe probe;
    private final ProviderModelFetcher modelFetcher;
    private final ProviderInferenceProbe inferenceProbe;
    private final NodeRuntimeService nodeRuntime;
    private final CredentialService credentials; // null in tests: everything uses the server's environment
    private SystemSettingStore settings;
    // Stored model lists carry per-model probe timestamps (Instant).
    private final ObjectMapper mapper = new ObjectMapper().registerModule(new JavaTimeModule());
    private final Object writeLock = new Object();
    private final Set<String> busy = ConcurrentHashMap.newKeySet();
    private final Map<String, String> lastError = new ConcurrentHashMap<>();
    /** The last install/upgrade per provider row, with its output; in memory, so a restart forgets it. */
    private final Map<String, InstallJob> jobs = new ConcurrentHashMap<>();
    /** Source label of the last model fetch per provider; in memory only, refilled by the next fetch. */
    private final Map<String, String> modelsSource = new ConcurrentHashMap<>();
    /** CLI key → when its login was last asked of the machine, and the answer: the probe spawns the CLI. */
    private final Map<String, LoginProbe> loginProbes = new ConcurrentHashMap<>();
    private static final java.time.Duration LOGIN_PROBE_TTL = java.time.Duration.ofSeconds(30);

    private record LoginProbe(Instant at, boolean loggedIn) {
    }
    private final ExecutorService installer = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "provider-install");
        t.setDaemon(true);
        return t;
    });
    private final ExecutorService lookup = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "provider-lookup");
        t.setDaemon(true);
        return t;
    });

    public ProviderService(ModelProviderStore store, ProviderProbe probe, ProviderModelFetcher modelFetcher,
                           ProviderInferenceProbe inferenceProbe, NodeRuntimeService nodeRuntime,
                           CredentialService credentials) {
        this.store = store;
        this.probe = probe;
        this.modelFetcher = modelFetcher;
        this.inferenceProbe = inferenceProbe;
        this.nodeRuntime = nodeRuntime;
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
        return ProviderCatalog.find("codex").filter(e -> credentials != null && credentials.allowsCliLogin(e.key()))
                .map(e -> java.util.List.of(new LocalLogin(e.key(), machineLogin(e, false)))).orElse(java.util.List.of());
    }

    public record LocalLogin(String cli, boolean loggedIn) {
    }

    /** The last catalogue and inference results obtained through the read-only local Codex subscription login. */
    public java.util.List<LocalLoginModel> localLoginModels() {
        return store.findByKey("codex").map(p -> parseModels(p.modelsJson()).stream()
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
        boolean in = "claude".equals(key) ? probe.claudeLoggedIn() : probe.codexLoggedIn();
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
                    entry.installable() ? NOT_INSTALLED : UNSUPPORTED, null, null, null, null, now, now);
            store.save(p);
            created.add(p);
        }
        if (!created.isEmpty()) {
            // Like a CLI added by hand: version and latest show up now, not at the next hourly sweep.
            lookup.execute(TenantContext.wrap(() -> created.forEach(p -> {
                refreshLatest(p);
                refreshLocal(p);
            })));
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
                entry.installable() ? NOT_INSTALLED : UNSUPPORTED, null, null, null, null, now, now);
        store.save(p);
        ModelProvider refreshed = entry.installable() ? refreshLocal(p) : p;
        if (entry.installable()) {
            // Network lookups off the request thread, so version and models show up without waiting for the slow cadence.
            lookup.execute(TenantContext.wrap(() -> {
                refreshLatest(p);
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
        lastError.remove(id);
        modelsSource.remove(id);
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

    /** Re-fetches the model list now (the detail page's Refresh button). Synchronous so the caller sees the result. */
    /** The list now; whether each model answers follows in the background (one inference per model). */
    public ProviderDto refreshModelsNow(String id) {
        ModelProvider refreshed = refreshModels(require(id));
        lookup.execute(TenantContext.wrap(() -> store.findById(id).ifPresent(x -> refreshInference(x, MANUAL_RECHECK_AFTER))));
        return toDto(refreshed);
    }

    /** "Check for updates": asks the registry for the latest version now, rather than at the hourly sweep. */
    public ProviderDto checkLatest(String id) {
        ModelProvider p = require(id);
        refreshLatest(p);
        return toDto(refreshLocal(require(id)));
    }

    /** The catalogue key of a provider row (the key pool is per CLI). */
    public String keyOf(String id) {
        return require(id).providerKey();
    }

    public ProviderDto install(String id) {
        return runAction(id, false);
    }

    public ProviderDto upgrade(String id) {
        return runAction(id, true);
    }

    /** Every listed CLI that isn't installed yet: installs queue behind one another (npm's folder isn't shareable). */
    public List<ProviderDto> installMissing() {
        List<ProviderDto> started = new ArrayList<>();
        for (ModelProvider p : store.list()) {
            ProviderDto d = toDto(p);
            if (d.installable() && !d.installed()) {
                started.add(install(p.id()));
            }
        }
        return started;
    }

    /** Every installed CLI with a newer release: upgrades queue behind one another. */
    public List<ProviderDto> upgradeOutdated() {
        List<ProviderDto> started = new ArrayList<>();
        for (ModelProvider p : store.list()) {
            ProviderDto d = toDto(p);
            if (d.installable() && d.installed() && d.upgradeAvailable()) {
                started.add(upgrade(p.id()));
            }
        }
        return started;
    }

    private ProviderDto runAction(String id, boolean upgrade) {
        ModelProvider p = require(id);
        ProviderCatalog.Entry entry = entryOf(p);
        String command = upgrade ? entry.upgradeCommand() : entry.installCommand();
        if (command == null) {
            throw new IllegalArgumentException("Install/upgrade is not available for " + entry.name() + " yet");
        }
        if (!busy.add(id)) {
            return toDto(p); // already installing
        }
        // One install at a time (npm's global folder isn't safe to write concurrently): a second one waits.
        InstallJob job = new InstallJob(upgrade ? "upgrade" : "install", "排队中：等前一个安装结束");
        jobs.put(id, job);
        installer.execute(TenantContext.wrap(() -> {
            lastError.remove(id);
            log.info("provider {}: {} started", entry.key(), upgrade ? "upgrade" : "install");
            // Dependencies first: a missing or too-old Node is installed (privately) before the CLI.
            if (nodeProblem(entry) != null) {
                try {
                    String problem = nodeRuntime.ensure(entry.minNode(), job);
                    if (problem != null) {
                        lastError.put(id, problem);
                        finish(id);
                        return;
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    finish(id);
                    return;
                }
            }
            execute(id, entry, command, job);
        }));
        return toDto(p);
    }

    /**
     * Why an npm install can't start: no Node on the search path, or one older than the package requires.
     * Null when it can. Checked up front so the row says "install Node first" instead of a raw npm failure.
     */
    private String nodeProblem(ProviderCatalog.Entry entry) {
        if (entry.minNode() == null) {
            return null;
        }
        Optional<String> node = nodeRuntime.version();
        if (node.isEmpty() || probe.findBinary("npm").isEmpty()) {
            return "需要 Node.js ≥ " + entry.minNode() + "（本机没有 Node.js / npm），请先在上方安装 Node.js";
        }
        if (ProviderProbe.isNewer(entry.minNode(), node.get())) {
            return "需要 Node.js ≥ " + entry.minNode() + "，当前为 " + node.get() + "，请先在上方安装新版 Node.js";
        }
        return null;
    }

    /** Runs a catalogue command as argv. Async: the result surfaces as status, not to a request. */
    private void execute(String id, ProviderCatalog.Entry entry, String command, InstallJob job) {
        try {
            String failure = runCommand(entry, command, job);
            // The system npm can't write its global folder (an apt/yum Node owned by root): rather than asking for
            // sudo, install the private Node and put the CLI beside it.
            if (failure != null && entry.minNode() != null && permissionDenied(failure) && !nodeRuntime.hasPrivate()) {
                log.info("provider {}: system npm can't write its global folder, retrying with a private Node", entry.key());
                job.step("系统 npm 没有写权限，改为安装 SuperAgent 自带的 Node.js 后重试");
                String problem = nodeRuntime.installPrivateNow(job);
                failure = problem != null ? problem : runCommand(entry, command, job);
            }
            if (failure != null) {
                lastError.put(id, failure);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            finish(id);
        }
    }

    private static boolean permissionDenied(String output) {
        return output.contains("EACCES") || output.contains("EPERM") || output.contains("permission denied");
    }

    /** Clears the busy mark and re-reads the row's state (installed? which version?). */
    private void finish(String id) {
        InstallJob job = jobs.get(id);
        if (job != null && job.running()) {
            job.finish(lastError.get(id));
        }
        busy.remove(id);
        store.findById(id).ifPresent(p -> {
            refreshLatest(p);
            refreshLocal(p);
            refreshModels(p);
        });
    }

    /**
     * One run of a catalogue command, its output streamed into the job line by line; null on success, else what
     * went wrong (the output's tail). npm runs at http log level so a slow download still shows progress, and a run
     * that prints nothing for {@link #QUIET} is stopped: npm retries an unreachable registry for a very long time.
     */
    private String runCommand(ProviderCatalog.Entry entry, String command, InstallJob job) throws InterruptedException {
        try {
            List<String> argv = new ArrayList<>(Arrays.asList(command.trim().split("\\s+")));
            boolean npm = "npm".equals(argv.get(0));
            Optional<Path> bin = probe.findBinary(argv.get(0));
            bin.ifPresent(b -> argv.set(0, b.toString()));
            if (npm) {
                argv.add("--loglevel=http");
            }
            // npm needs node on PATH; a service process often lacks the global bin dirs.
            java.util.Map<String, String> env = new java.util.LinkedHashMap<>();
            env.put("PATH", String.join(File.pathSeparator, probe.searchPath()));
            // The private Node's npm installs beside it — whatever prefix a user/global npmrc names — so the CLI
            // lands on the search path and nothing outside SuperAgent's data dir changes.
            bin.flatMap(nodeRuntime::privatePrefixFor).ifPresent(prefix -> env.put("npm_config_prefix", prefix.toString()));
            job.step("运行 " + String.join(" ", argv));
            com.superagent.core.process.LaunchedProcess proc = com.superagent.runtime.process.Processes.launcher().launch(com.superagent.core.process.LaunchSpec.of(argv, null).inheritEnv(true).tracked(false).stderr(com.superagent.core.process.LaunchSpec.Output.MERGE).env(env));
            java.util.concurrent.atomic.AtomicLong lastOutputAt = new java.util.concurrent.atomic.AtomicLong(System.nanoTime());
            StringBuilder out = new StringBuilder();
            // Drain while waiting: npm can print enough to fill the pipe and block forever.
            Thread reader = Thread.ofVirtual().start(() -> {
                try (var r = new java.io.BufferedReader(new java.io.InputStreamReader(proc.stdout(), StandardCharsets.UTF_8))) {
                    for (String line; (line = r.readLine()) != null; ) {
                        lastOutputAt.set(System.nanoTime());
                        String clean = line.replaceAll("\u001B\\[[;\\d]*[A-Za-z]", "").stripTrailing();
                        if (!clean.isBlank()) {
                            job.line(clean);
                            synchronized (out) {
                                out.append(clean).append('\n');
                            }
                        }
                    }
                } catch (IOException ignored) {
                    // process gone
                }
            });
            long deadline = System.nanoTime() + TOTAL.toNanos();
            String stopped = null;
            while (!proc.waitFor(java.time.Duration.ofSeconds(1))) {
                if (System.nanoTime() - lastOutputAt.get() > QUIET.toNanos()) {
                    stopped = QUIET.toMinutes() + " 分钟没有任何输出，已停止。多半是连不上 npm 源"
                            + (npm ? "（默认 registry.npmjs.org，配了镜像则是镜像地址）" : "") + "，请检查服务器网络或代理";
                } else if (System.nanoTime() > deadline) {
                    stopped = "超过 " + TOTAL.toMinutes() + " 分钟仍未完成，已停止";
                }
                if (stopped != null) {
                    proc.kill();
                    proc.waitFor(java.time.Duration.ofSeconds(10));
                    break;
                }
            }
            reader.join(5_000);
            String output;
            synchronized (out) {
                output = out.toString();
            }
            if (stopped != null || proc.exitCode() != 0) {
                String why = stopped != null ? stopped : InstallFailures.summarize(output, proc.exitCode());
                log.warn("provider {} command failed ({}): {}", entry.key(), command, why);
                return why;
            }
            log.info("provider {} command succeeded: {}", entry.key(), command);
            return null;
        } catch (IOException e) {
            log.warn("provider {} command could not start: {}", entry.key(), e.getMessage());
            return "无法启动：" + e.getMessage();
        }
    }

    private static final java.time.Duration QUIET = java.time.Duration.ofMinutes(3);
    private static final java.time.Duration TOTAL = java.time.Duration.ofMinutes(30);

    /** The last install/upgrade of a row, with its output; null when there's been none since the server started. */
    public com.superagent.api.provider.InstallLogDto installLog(String id) {
        require(id);
        InstallJob job = jobs.get(id);
        return job == null ? null : job.toDto();
    }

    // --- refreshes (driven by ProviderStatusChecker) ---

    /**
     * Cheap local probe: binary on PATH, version, auth signal. Skips entries mid-install. An install-only CLI
     * has no auth to check (nothing runs on it): it's just installed, or due an upgrade.
     */
    ModelProvider refreshLocal(ModelProvider p) {
        if (!p.enabled()) {
            return p;
        }
        ProviderCatalog.Entry entry = entryOf(p);
        if (!entry.installable() || busy.contains(p.id())) {
            return p;
        }
        // Probe outside the lock (it runs a process); only the read-modify-write is serialized.
        Optional<Path> bin = probe.findBinary(entry.cli());
        boolean installed = bin.isPresent();
        String version = bin.flatMap(b -> probe.version(b, entry)).orElse(null);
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
            boolean outdated = ProviderProbe.isNewer(cur.latestVersion(), version);
            String status = !installed ? NOT_INSTALLED
                    : !entry.supported() ? (outdated ? NEEDS_UPGRADE : INSTALLED)
                    : !auth ? NO_AUTH
                    : outdated ? NEEDS_UPGRADE
                    : OK;
            return cur.withStatus(installed, auth, version, cur.latestVersion(), status);
        });
    }

    /** Network probe for the latest published version (slow cadence). */
    ModelProvider refreshLatest(ModelProvider p) {
        if (!p.enabled()) {
            return p;
        }
        ProviderCatalog.Entry entry = entryOf(p);
        if (!entry.installable()) {
            return p;
        }
        Optional<String> latest = probe.latestNpmVersion(entry.npmPackage());
        if (latest.isEmpty()) {
            return p;
        }
        return update(p, cur -> latest.get().equals(cur.latestVersion()) ? cur : cur.withLatestVersion(latest.get()));
    }

    /** Fetches the model list from the CLI / its credentials. A failure keeps the last good list and records why. */
    ModelProvider refreshModels(ModelProvider p) {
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
        List<ProviderModelDto> fetched;
        try {
            ProviderModelFetcher.Result result = modelFetcher.fetch(entry.key(), currentCredential(entry.key()));
            fetched = ownModels(entry.key(), result.models());
            error = null;
            modelsSource.put(p.id(), result.source());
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
                    empty ? "端点没有返回模型列表，保留了上一次的列表" : newError);
        });
        if (added.get()) {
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
        java.time.Duration healthy = healthyRecheck(entryOf(p).key());
        return sweepDue(p, m -> dueForSweep(m, Instant.now(), healthy),
                HEALTHY_RECHECK.minus(SWEEP_SLACK), FAILING_RECHECK.minus(SWEEP_SLACK));
    }

    /** How long a model that answered stays trusted: a week when checking it means running the CLI itself. */
    private java.time.Duration healthyRecheck(String providerKey) {
        return ProviderInferenceProbe.checksThroughCli(providerKey, currentCredential(providerKey))
                ? CLI_HEALTHY_RECHECK : HEALTHY_RECHECK;
    }

    /** {@code all}: every model (another endpoint, a new CLI); else as the scheduled sweep. */
    boolean refreshInference(ModelProvider p, boolean all) {
        if (!p.enabled()) {
            return true;
        }
        return all ? refreshInference(p, java.time.Duration.ZERO) : refreshInference(p);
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
     * Checks that each listed model answers, in parallel: those not checked within {@code freshEnough}. A round
     * already running for this CLI isn't started twice.
     */
    boolean refreshInference(ModelProvider p, java.time.Duration freshEnough) {
        Instant now = Instant.now();
        return sweepDue(p, m -> m.inferCheckedAt() == null || !m.inferCheckedAt().plus(freshEnough).isAfter(now),
                freshEnough, freshEnough);
    }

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
        if (credentials != null && !canAuthenticate(entry.key())) {
            return true; // neither an own key nor an enabled, logged-in local CLI can test these models
        }
        if (speechProbes != null && speechOk != null) {
            speechProbes.check(entry.key(), speechOk, speechFailing); // the speech models on this key: subtitle tasks use what answers
        }
        Map<String, ProviderModelDto> results = new java.util.concurrent.ConcurrentHashMap<>();
        com.superagent.core.chat.RunCredential credential = currentCredential(entry.key());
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

    private String toJson(List<ProviderModelDto> models) {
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

    private List<ProviderModelDto> parseModels(String json) {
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
        String status = busy.contains(p.id()) ? INSTALLING : p.status();
        InstallJob job = jobs.get(p.id());
        return new ProviderDto(p.id(), e.key(), e.name(), e.cli(), p.enabled(), e.supported(), e.installable(), e.preview(),
                e.minNode(), p.installed(), p.canInfer(),
                p.currentVersion(), p.latestVersion(), ProviderProbe.isNewer(p.latestVersion(), p.currentVersion()),
                status, e.installCommand(), e.upgradeCommand(),
                parseModels(p.modelsJson()), modelsSource.get(p.id()), p.modelsError(), p.modelsCheckedAt(),
                lastError.get(p.id()), job == null ? null : job.currentStep(), job != null,
                p.lastCheckedAt(), p.createdAt(), checking.get(p.id()), checkTokens24h(e.key()),
                TenantContext.current().map(id -> com.superagent.core.tenant.Company.DEFAULT_ID.equals(id)).orElse(false));
    }


    private static String tail(String s) {
        return s.length() <= 600 ? s : s.substring(s.length() - 600);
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
        installer.shutdownNow();
        lookup.shutdownNow();
        checks.shutdownNow();
    }
}
