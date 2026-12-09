package com.superagent.platform.apikey;

import com.superagent.api.apikey.ApiKeyDto;
import com.superagent.core.apikey.ApiKey;
import com.superagent.core.apikey.ApiKeyStore;
import com.superagent.core.error.NotFoundException;
import com.superagent.core.security.SecretCipher;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * The company's shared API key pool: a key may serve an OpenAI-compatible endpoint, an Anthropic-compatible one, or
 * both. Every CLI a run uses is pointed at the matching endpoint and gets the same secret; the pool is tried in
 * priority order, so one working key keeps the company running.
 */
@Service
public class ApiKeyService {

    private static final java.net.http.HttpClient HTTP = java.net.http.HttpClient.newBuilder()
            .connectTimeout(java.time.Duration.ofSeconds(10))
            .followRedirects(java.net.http.HttpClient.Redirect.NEVER) // a redirect must not carry the key elsewhere
            .build();
    private static final com.fasterxml.jackson.databind.ObjectMapper JSON = new com.fasterxml.jackson.databind.ObjectMapper();

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(ApiKeyService.class);

    private final ApiKeyStore store;
    private final SecretCipher cipher;
    private com.superagent.platform.provider.ProviderInferenceProbe inference;
    /** Model health belongs to the Key that was actually probed, not to a shared CLI cache. */
    private final java.util.concurrent.ConcurrentMap<String, java.util.Map<String, ModelState>> modelHealth =
            new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.concurrent.ConcurrentMap<String, List<ApiKeyDto.Discovered>> checkedCatalog = new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.Set<String> checkingKeys = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private final java.util.concurrent.ConcurrentMap<String, Long> generations = new java.util.concurrent.ConcurrentHashMap<>();
    private org.springframework.context.ApplicationEventPublisher events;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setEvents(org.springframework.context.ApplicationEventPublisher events) { this.events = events; }
    public record ModelsChanged(java.util.Set<String> removed) { }
    private synchronized void invalidate(String id) {
        String scope = cacheKey(id);
        generations.merge(scope, 1L, Long::sum);
        List<ApiKeyDto.Discovered> old = checkedCatalog.remove(scope);
        if (events != null) events.publishEvent(new ModelsChanged(old == null ? java.util.Set.of() :
                old.stream().filter(m -> ApiKey.OK.equals(m.status())).map(ApiKeyDto.Discovered::id).collect(java.util.stream.Collectors.toSet())));
    }
    private final java.util.concurrent.ExecutorService modelChecks = java.util.concurrent.Executors.newFixedThreadPool(2, r -> {
        Thread t = new Thread(r, "api-key-model-check"); t.setDaemon(true); return t;
    });
    private String cacheKey(String id) { return com.superagent.core.tenant.TenantContext.require() + "/" + id; }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setInference(com.superagent.platform.provider.ProviderInferenceProbe inference) {
        this.inference = inference;
    }
    /** Tests only: an explicit guard, so a fake local server can answer. */
    private com.superagent.core.net.EgressGuard guardOverride;
    void useGuard(com.superagent.core.net.EgressGuard guard) {
        this.guardOverride = guard;
    }

    /** Keys may point at internal endpoints (an internal model gateway); the guard still checks the scheme. */
    private com.superagent.core.net.EgressGuard guard() {
        return guardOverride != null ? guardOverride : com.superagent.core.net.EgressGuard.ANY;
    }

    /** Re-lists the CLIs' models after a key changed; lazy, so the two services can point at each other. */
    private org.springframework.beans.factory.ObjectProvider<com.superagent.platform.provider.ProviderService> providers;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setProviders(org.springframework.beans.factory.ObjectProvider<com.superagent.platform.provider.ProviderService> providers) {
        this.providers = providers;
    }

    private void modelsMayHaveChanged() {
        if (providers != null) {
            providers.ifAvailable(p -> p.refreshModelsInBackground());
        }
    }

    /** The CLIs' stored model lists (read directly, not through ProviderService: that would close a bean cycle). */
    private com.superagent.core.provider.ModelProviderStore providerModels;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setProviderModels(com.superagent.core.provider.ModelProviderStore providerModels) {
        this.providerModels = providerModels;
    }

    /** The company's settings, for a model's learned "Runs on" override (cost.cli.<model>). */
    private com.superagent.core.settings.SystemSettingStore settings;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setSettings(com.superagent.core.settings.SystemSettingStore settings) {
        this.settings = settings;
    }

    /** The machine's own CLI config (Claude settings, Codex auth, Kimi config), read on import; null in tests. */
    private com.superagent.platform.provider.MachineCredentials machine;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setMachine(com.superagent.platform.provider.MachineCredentials machine) {
        this.machine = machine;
    }

    public ApiKeyService(ApiKeyStore store, SecretCipher cipher) {
        this.store = store;
        this.cipher = cipher;
    }

    public List<ApiKeyDto> list() {
        return store.list().stream().map(this::toDto).toList();
    }

    /** Per-key counts from completed checks; no inference or remote catalogue call on list rendering. */
    public java.util.Map<String, Long> modelCounts() {
        java.util.Map<String, Long> counts = new java.util.HashMap<>();
        for (ApiKey k : store.list()) {
            counts.put(k.id(), checkedCatalog.getOrDefault(cacheKey(k.id()), List.of()).stream()
                    .filter(m -> ApiKey.OK.equals(m.status())).count());
        }
        return counts;
    }

    /**
     * The models the enabled keys can reach: the OpenAI-compatible endpoint's list and the Anthropic one's, merged
     * by model id. Each is given the CLI its vendor owns, so the Models page can say where it would run.
     */
    public List<ApiKeyDto.Discovered> discover() {
        java.util.List<ApiKeyDto.Discovered> out = new java.util.ArrayList<>();
        for (ApiKey k : store.list()) {
            // The Add model dropdown is deliberately conservative: only a Key already checked healthy may offer
            // models. Unknown and failing keys must not leak models into the company's selectable list.
            if (!k.enabled() || !ApiKey.OK.equals(k.status())) {
                continue;
            }
            out.addAll(checkedCatalog.getOrDefault(cacheKey(k.id()), List.of()).stream()
                    .filter(m -> ApiKey.OK.equals(m.status())).toList());
        }
        return out;
    }

    private static String openaiModelsUrl(String base) {
        String plan = planRoot(base);
        return plan != null ? plan + "/v1/models" : openaiRoot(base) + "/models";
    }

    /**
     * OpenAI-compatible endpoints live under {@code /v1}; a gateway pasted as a bare host needs it appended, or every
     * CLI calls {@code /chat/completions} and {@code /responses} at the site root and gets a 404.
     */
    static String openaiRoot(String base) {
        if (base == null || base.isBlank()) {
            return base;
        }
        String b = base.strip().replaceAll("/+$", "");
        try {
            java.net.URI u = java.net.URI.create(b);
            String path = u.getPath() == null ? "" : u.getPath();
            return path.isEmpty() || "/".equals(path) ? b + "/v1" : b;
        } catch (RuntimeException e) {
            return b;
        }
    }

    private static String anthropicModelsUrl(String base) {
        String plan = planRoot(base);
        if (plan != null) {
            return plan + "/v1/models";
        }
        String b = base.replaceAll("/+$", "");
        return b.endsWith("/v1") ? b + "/models" : b + "/v1/models";
    }

    /** A plan endpoint ({@code …/plan/v3}) lists models on the site root's {@code /v1/models}. */
    private static String planRoot(String base) {
        try {
            java.net.URI u = java.net.URI.create(base.strip());
            String path = u.getPath() == null ? "" : u.getPath();
            if (path.matches(".*/plan(/[^/]+)?") && u.getScheme() != null && u.getRawAuthority() != null) {
                return u.getScheme() + "://" + u.getRawAuthority();
            }
        } catch (RuntimeException ignored) {
            // not a URL: use the endpoint as given
        }
        return null;
    }

    private List<String> fetchModels(String url, String key, boolean bearer) {
        try {
            // Admin-entered endpoints: never let one point the key at the server's own network.
            guard().check(url);
            java.net.http.HttpRequest request = java.net.http.HttpRequest.newBuilder(java.net.URI.create(url))
                    .timeout(java.time.Duration.ofSeconds(20))
                    .header(bearer ? "Authorization" : "x-api-key", bearer ? "Bearer " + key : key)
                    .GET().build();
            java.net.http.HttpResponse<String> res = HTTP.send(request, java.net.http.HttpResponse.BodyHandlers.ofString());
            if (res.statusCode() != 200) {
                return List.of();
            }
            com.fasterxml.jackson.databind.JsonNode root = JSON.readTree(res.body());
            List<String> ids = new java.util.ArrayList<>();
            root.path("data").forEach(m -> {
                String id = m.path("id").asText("");
                if (!id.isBlank()) {
                    ids.add(id);
                }
            });
            return ids;
        } catch (Exception e) {
            return List.of();
        }
    }

    /** The CLI a model's vendor owns; models with no dedicated CLI fall back to the protocol's generic one. */
    /** The CLI that runs this model: a learned or admin override first, else the vendor's own. */
    private String cliOf(String modelId) {
        if (settings != null) {
            try {
                String saved = settings.all().get(com.superagent.core.provider.ModelCliSetting.key(modelId));
                if (saved != null && !saved.isBlank()) {
                    return saved.strip();
                }
            } catch (RuntimeException ignored) {
                // fall back to the vendor's own
            }
        }
        return nativeCli(modelId);
    }

    public static String nativeCli(String id) {
        String m = id.toLowerCase(java.util.Locale.ROOT);
        if (m.startsWith("claude")) return "claude";
        if (m.startsWith("gpt") || m.startsWith("o1") || m.startsWith("o3") || m.startsWith("o4")
                || m.startsWith("codex")) return "codex";
        if (m.contains("kimi")) return "kimi";
        if (m.contains("qwen")) return "qwen";
        if (m.contains("deepseek")) return "deepseek";
        if (m.contains("glm") || m.contains("chatglm")) return "glm";
        if (m.contains("grok")) return "grok";
        if (m.contains("gemini")) return "gemini";
        if (m.contains("minimax")) return "minimax";
        if (m.contains("codebuddy")) return "codebuddy";
        if (m.contains("qoder")) return "qoder";
        return "opencode"; // provider-neutral, for models no vendor CLI owns
    }

    public ApiKeyDto create(ApiKeyDto.Save req) {
        String key = req.apiKey() == null ? "" : req.apiKey().strip();
        if (key.isEmpty()) {
            throw new IllegalArgumentException("API Key 不能为空");
        }
        Instant now = Instant.now();
        int next = store.list().stream().mapToInt(ApiKey::priority).max().orElse(0) + 1;
        ApiKey saved = store.save(new ApiKey(UUID.randomUUID().toString(), name(req.name()), base(req.openaiBaseUrl()),
                base(req.anthropicBaseUrl()), cipher.encrypt(key), Boolean.TRUE.equals(req.anthropicBearer()),
                req.enabled() == null || req.enabled(), next, ApiKey.UNKNOWN, null, null, now, now));
        modelsMayHaveChanged(); // a new key: the CLIs' model lists are re-read
        if (saved.enabled() && com.superagent.core.tenant.TenantContext.current().isPresent()) refreshModelsNow(saved.id());
        return toDto(saved);
    }

    public synchronized ApiKeyDto update(String id, ApiKeyDto.Save req) {
        ApiKey current = require(id);
        if (com.superagent.core.tenant.TenantContext.current().isPresent()) invalidate(id);
        String keyCipher = current.keyCipher();
        String openai = base(req.openaiBaseUrl());
        String anthropic = base(req.anthropicBaseUrl());
        boolean newKey = req.apiKey() != null && !req.apiKey().isBlank();
        boolean moved = !java.util.Objects.equals(openai, current.openaiBaseUrl())
                || !java.util.Objects.equals(anthropic, current.anthropicBaseUrl());
        boolean enabledChanged = req.enabled() != null && req.enabled() != current.enabled();
        if (newKey) {
            keyCipher = cipher.encrypt(req.apiKey().strip());
        }
        ApiKey saved = store.save(new ApiKey(current.id(), name(req.name()), openai,
                anthropic, keyCipher,
                req.anthropicBearer() == null ? current.anthropicBearer() : req.anthropicBearer(),
                req.enabled() == null ? current.enabled() : req.enabled(), current.priority(), ApiKey.UNKNOWN, null,
                null, current.createdAt(), Instant.now()));
        if (newKey || moved || enabledChanged) {
            modelsMayHaveChanged(); // another key or endpoint: the CLIs' model lists are re-read
        }
        if (saved.enabled() && com.superagent.core.tenant.TenantContext.current().isPresent()) refreshModelsNow(id);
        return toDto(saved);
    }

    public synchronized void delete(String id) {
        require(id);
        store.delete(id);
        invalidate(id);
        modelsMayHaveChanged(); // the models this key reached are gone from the CLIs' lists
    }

    public synchronized ApiKeyDto setEnabled(String id, boolean enabled) {
        ApiKey current = require(id);
        ApiKey saved = store.save(current.withEnabled(enabled));
        if (current.enabled() != enabled) {
            if (!enabled) invalidate(id);
            else refreshModelsNow(id);
            modelsMayHaveChanged();
        }
        return toDto(saved);
    }

    public List<ApiKeyDto> order(List<String> ids) {
        if (ids == null) {
            return list();
        }
        for (int i = 0; i < ids.size(); i++) {
            ApiKey k = store.find(ids.get(i)).orElse(null);
            if (k != null) {
                store.save(k.withPriority(i + 1));
            }
        }
        return list();
    }


    /** A key from the pool to run a CLI on: its endpoint for this CLI's protocol. */
    public record PoolCredential(String keyId, String protocol, com.superagent.core.chat.RunCredential credential) {
    }

    /** The best enabled key for {@code providerKey}'s protocol (ok first, then unknown, then failing; priority order). */
    public java.util.Optional<PoolCredential> poolCredential(String providerKey) {
        return pool(providerKey, null, null);
    }

    /** Only a Key whose own completed model check succeeded may serve a model-specific run. */
    public java.util.Optional<PoolCredential> poolCredential(String providerKey, String model) {
        return pool(providerKey, null, model);
    }

    /** The next key after {@code afterId} that could run this CLI, for a retry after the first failed. */
    public java.util.Optional<PoolCredential> nextPoolCredential(String providerKey, String afterId) {
        return pool(providerKey, afterId, null);
    }

    public java.util.Optional<PoolCredential> nextPoolCredential(String providerKey, String afterId, String model) {
        return pool(providerKey, afterId, model);
    }

    private java.util.Optional<PoolCredential> pool(String providerKey, String afterId, String model) {
        String protocol = com.superagent.core.provider.ProviderCatalog.find(providerKey)
                .map(e -> e.access().protocol()).orElse(null);
        if (!"openai".equals(protocol) && !"anthropic".equals(protocol)) {
            return java.util.Optional.empty(); // this CLI speaks a protocol the shared pool doesn't
        }
        java.util.List<ApiKey> keys = store.list().stream().filter(ApiKey::enabled)
                .sorted(java.util.Comparator.comparingInt((ApiKey k) -> rank(k.status()))
                        .thenComparingInt(ApiKey::priority))
                .toList();
        boolean afterSeen = afterId == null || afterId.isBlank();
        for (ApiKey k : keys) {
            if (!afterSeen) {
                if (k.id().equals(afterId) || ("pool:" + k.id()).equals(afterId)) {
                    afterSeen = true;
                }
                continue;
            }
            if (model != null && !model.isBlank() && (!ApiKey.OK.equals(k.status()) ||
                    checkedCatalog.getOrDefault(cacheKey(k.id()), List.of()).stream().noneMatch(m ->
                            model.equals(m.id()) && ApiKey.OK.equals(m.status()) && protocol.equals(m.source())))) {
                continue;
            }
            String base = "openai".equals(protocol) ? openaiRoot(k.openaiBaseUrl()) : k.anthropicBaseUrl();
            if (base == null || base.isBlank()) {
                continue;
            }
            boolean bearer = "openai".equals(protocol) || k.anthropicBearer();
            try {
                String secret = cipher.decrypt(k.keyCipher());
                return java.util.Optional.of(new PoolCredential(k.id(), protocol,
                        new com.superagent.core.chat.RunCredential("pool:" + k.id(), base, secret, bearer)));
            } catch (RuntimeException e) {
                // unreadable key (the master key changed): try the next one
            }
        }
        return java.util.Optional.empty();
    }

    public boolean hasPoolCredential(String providerKey) {
        return pool(providerKey, null, null).isPresent();
    }

    /** A run on this key failed at the endpoint: keep the reason, so the next attempt starts with a lower-priority key. */
    public void markFailed(String keyId, String error) {
        String id = keyId != null && keyId.startsWith("pool:") ? keyId.substring(5) : keyId;
        store.find(id).ifPresent(k -> store.save(k.withStatus(ApiKey.ERROR,
                error == null ? null : error.substring(0, Math.min(900, error.length())), Instant.now())));
    }

    private static int rank(String status) {
        return ApiKey.OK.equals(status) ? 0 : ApiKey.ERROR.equals(status) ? 2 : 1;
    }


    /** One key's health now: the OpenAI endpoint, else the Anthropic one; a 200 means the key works. */
    public ApiKeyDto checkNow(String id) {
        ApiKey checked = checkOne(require(id));
        store.save(checked);
        return toDto(checked);
    }

    /** Every enabled key, for the periodic check and the page's "check" action. */
    public void checkAll() {
        for (ApiKey k : store.list()) {
            if (!k.enabled()) {
                continue;
            }
            try {
                store.save(checkOne(k));
            } catch (RuntimeException e) {
                log.warn("key {} check failed: {}", k.id(), e.getMessage());
            }
        }
    }

    private ApiKey checkOne(ApiKey k) {
        if (!k.enabled()) {
            return k;
        }
        String secret;
        try {
            secret = cipher.decrypt(k.keyCipher());
        } catch (RuntimeException e) {
            return k.withStatus(ApiKey.ERROR, "Key 无法解密（主密钥可能已更换）", Instant.now());
        }
        boolean hasOpenai = k.openaiBaseUrl() != null && !k.openaiBaseUrl().isBlank();
        boolean hasAnthropic = k.anthropicBaseUrl() != null && !k.anthropicBaseUrl().isBlank();
        if (!hasOpenai && !hasAnthropic) {
            return k.withStatus(ApiKey.UNKNOWN, "没有配置地址", Instant.now());
        }
        java.util.List<String> errors = new java.util.ArrayList<>();
        if (hasOpenai) {
            Probe p = probe(openaiModelsUrl(k.openaiBaseUrl()), secret, true);
            if (p.ok()) {
                return k.withStatus(ApiKey.OK, null, Instant.now());
            }
            errors.add("OpenAI：" + p.error());
        }
        if (hasAnthropic) {
            Probe p = probe(anthropicModelsUrl(k.anthropicBaseUrl()), secret, k.anthropicBearer());
            if (p.ok()) {
                return k.withStatus(ApiKey.OK, null, Instant.now());
            }
            errors.add("Anthropic：" + p.error());
        }
        return k.withStatus(ApiKey.ERROR, String.join("；", errors), Instant.now());
    }

    /** Tries a key against its endpoints before it is saved (the dialog's Test); nothing is stored. */
    public ApiKeyDto.TestResult test(ApiKeyDto.Save req) {
        return probeKey(req.apiKey(), req.openaiBaseUrl(), req.anthropicBaseUrl(), req.anthropicBearer());
    }

    /**
     * The edit dialog's Test: a typed key is tried as given, an empty one stands for the saved key — so changing only
     * the endpoints is still tested before it is saved.
     */
    public ApiKeyDto.TestResult testSaved(String id, ApiKeyDto.Save req) {
        String typed = req.apiKey() == null ? "" : req.apiKey().strip();
        if (!typed.isEmpty()) {
            return probeKey(typed, req.openaiBaseUrl(), req.anthropicBaseUrl(), req.anthropicBearer());
        }
        String secret;
        try {
            secret = cipher.decrypt(require(id).keyCipher());
        } catch (RuntimeException e) {
            return new ApiKeyDto.TestResult(false, "已保存的 Key 无法读取（主密钥可能已更换）");
        }
        return probeKey(secret, req.openaiBaseUrl(), req.anthropicBaseUrl(), req.anthropicBearer());
    }

    private ApiKeyDto.TestResult probeKey(String key, String openaiBase, String anthropicBase, Boolean bearer) {
        String secret = key == null ? "" : key.strip();
        if (secret.isEmpty()) {
            return new ApiKeyDto.TestResult(false, "还没有填写 API Key");
        }
        String openai = base(openaiBase);
        String anthropic = base(anthropicBase);
        if (openai == null && anthropic == null) {
            return new ApiKeyDto.TestResult(false, "没有配置地址");
        }
        java.util.List<String> errors = new java.util.ArrayList<>();
        if (openai != null) {
            Probe p = probe(openaiModelsUrl(openai), secret, true);
            if (p.ok()) {
                return new ApiKeyDto.TestResult(true, null);
            }
            errors.add("OpenAI：" + p.error());
        }
        if (anthropic != null) {
            Probe p = probe(anthropicModelsUrl(anthropic), secret, Boolean.TRUE.equals(bearer));
            if (p.ok()) {
                return new ApiKeyDto.TestResult(true, null);
            }
            errors.add("Anthropic：" + p.error());
        }
        return new ApiKeyDto.TestResult(false, String.join("；", errors));
    }

    private record Probe(boolean ok, String error) {
    }

    private Probe probe(String url, String key, boolean bearer) {
        try {
            guard().check(url);
            java.net.http.HttpRequest request = java.net.http.HttpRequest.newBuilder(java.net.URI.create(url))
                    .timeout(java.time.Duration.ofSeconds(20))
                    .header(bearer ? "Authorization" : "x-api-key", bearer ? "Bearer " + key : key)
                    .GET().build();
            java.net.http.HttpResponse<String> res = HTTP.send(request, java.net.http.HttpResponse.BodyHandlers.ofString());
            return res.statusCode() == 200 ? new Probe(true, null) : new Probe(false, "HTTP " + res.statusCode());
        } catch (Exception e) {
            return new Probe(false, e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
        }
    }


    /**
     * Adds the keys the server machine already has in its CLI configs to the shared pool — the one-key import the
     * API Keys page offers. Only the built-in company may read the operator's own keys.
     */
    public ApiKeyDto.ImportResult importMachine() {
        if (!com.superagent.core.tenant.Company.DEFAULT_ID.equals(com.superagent.core.tenant.TenantContext.require())) {
            throw new com.superagent.platform.provider.MachineImportForbiddenException();
        }
        java.util.Set<String> known = new java.util.HashSet<>();
        for (ApiKey k : store.list()) {
            try {
                known.add(cipher.decrypt(k.keyCipher()));
            } catch (RuntimeException ignored) {
                // unreadable: it can't be matched either
            }
        }
        int found = 0, added = 0, kept = 0;
        if (machine != null) {
            for (com.superagent.core.provider.ProviderCatalog.Entry e : com.superagent.core.provider.ProviderCatalog.all()) {
                if (!e.supported()) {
                    continue;
                }
                String protocol = e.access().protocol();
                if (!"openai".equals(protocol) && !"anthropic".equals(protocol)) {
                    continue; // a protocol the shared pool can't drive
                }
                for (com.superagent.platform.provider.MachineCredentials.Found f : machine.find(e.key())) {
                    found++;
                    if (!known.add(f.apiKey())) {
                        kept++;
                        continue;
                    }
                    String base = f.baseUrl() != null && !f.baseUrl().isBlank()
                            ? f.baseUrl() : e.access().defaultBaseUrl();
                    if (base == null || base.isBlank()) {
                        kept++;
                        continue;
                    }
                    Instant now = Instant.now();
                    int next = store.list().stream().mapToInt(ApiKey::priority).max().orElse(0) + 1;
                    store.save(new ApiKey(UUID.randomUUID().toString(), "本机：" + f.where(),
                            "openai".equals(protocol) ? base : null,
                            "anthropic".equals(protocol) ? base : null,
                            cipher.encrypt(f.apiKey()), f.bearer(), true, next, ApiKey.UNKNOWN, null, null, now, now));
                    added++;
                }
            }
        }
        return new ApiKeyDto.ImportResult(found, added, kept);
    }


    /** The models this one key can reach from its endpoints (a fresh look, for the key's detail page). */
    public List<ApiKeyDto.Discovered> models(String id) {
        ApiKey k = require(id);
        List<ApiKeyDto.Discovered> cached = checkedCatalog.get(cacheKey(id));
        if (cached != null) return cached;
        return fetchKeyModels(k);
    }

    private List<ApiKeyDto.Discovered> fetchKeyModels(ApiKey k) {
        String secret;
        try {
            secret = cipher.decrypt(k.keyCipher());
        } catch (RuntimeException e) {
            return List.of();
        }
        java.util.Map<String, ApiKeyDto.Discovered> out = new java.util.LinkedHashMap<>();
        if (k.openaiBaseUrl() != null && !k.openaiBaseUrl().isBlank()) {
            for (String m : fetchModels(openaiModelsUrl(k.openaiBaseUrl()), secret, true)) {
                out.putIfAbsent(m, discovered(m, "openai", k));
            }
        }
        if (k.anthropicBaseUrl() != null && !k.anthropicBaseUrl().isBlank()) {
            for (String m : fetchModels(anthropicModelsUrl(k.anthropicBaseUrl()), secret, k.anthropicBearer())) {
                out.putIfAbsent(m, discovered(m, "anthropic", k));
            }
        }
        return new java.util.ArrayList<>(out.values());
    }

    /** Re-read this Key's catalogue and probe every model through this exact Key, asynchronously-friendly callers wait/poll. */
    public List<ApiKeyDto.Discovered> refreshModelsNow(String id) {
        ApiKey key = require(id);
        String scope = cacheKey(id);
        if (checkingKeys.add(scope)) {
            long generation = generations.getOrDefault(scope, 0L);
            modelChecks.execute(com.superagent.core.tenant.TenantContext.wrap(() -> {
                try {
                    ApiKey checked = checkOne(key);
                    List<ApiKeyDto.Discovered> listed = fetchKeyModels(key);
                    List<ApiKeyDto.Discovered> results = new java.util.ArrayList<>();
                    for (ApiKeyDto.Discovered m : listed) {
                        String error = null;
                        try { probeModel(key, m); } catch (Exception e) { error = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage(); }
                        results.add(new ApiKeyDto.Discovered(m.id(), m.cli(), m.source(), error == null ? ApiKey.OK : ApiKey.ERROR, key.name(), error));
                    }
                    // A disabled, deleted or edited Key must never regain results from an older in-flight check.
                    synchronized (this) { store.find(id).filter(ApiKey::enabled)
                            .filter(current -> generations.getOrDefault(scope, 0L) == generation)
                            .filter(current -> java.util.Objects.equals(current.keyCipher(), key.keyCipher())
                                    && java.util.Objects.equals(current.openaiBaseUrl(), key.openaiBaseUrl())
                                    && java.util.Objects.equals(current.anthropicBaseUrl(), key.anthropicBaseUrl())
                                    && current.anthropicBearer() == key.anthropicBearer())
                            .ifPresent(current -> { store.save(current.withStatus(checked.status(), checked.lastError(), checked.checkedAt()));
                                checkedCatalog.put(scope, List.copyOf(results));
                                if (events != null) events.publishEvent(new ModelsChanged(java.util.Set.of())); }); }
                } finally {
                    checkingKeys.remove(scope);
                    if (generations.getOrDefault(scope, 0L) != generation) {
                        store.find(id).filter(ApiKey::enabled).ifPresent(current -> refreshModelsNow(id));
                    }
                }
            }));
        }
        return checkedCatalog.getOrDefault(scope, List.of());
    }

    public boolean modelsChecking(String id) {
        require(id);
        return checkingKeys.contains(cacheKey(id));
    }

    private void probeModel(ApiKey key, ApiKeyDto.Discovered model) throws Exception {
        boolean anthropic = "anthropic".equals(model.source());
        String base = anthropic ? key.anthropicBaseUrl().replaceAll("/+$", "") : openaiRoot(key.openaiBaseUrl());
        String url = anthropic ? (base.endsWith("/v1") ? base : base + "/v1") + "/messages" : base + "/chat/completions";
        guard().check(url);
        var body = JSON.createObjectNode().put("model", model.id()).put("max_tokens", 8);
        body.putArray("messages").addObject().put("role", "user").put("content", "1");
        String secret = cipher.decrypt(key.keyCipher());
        boolean bearer = !anthropic || key.anthropicBearer();
        var req = java.net.http.HttpRequest.newBuilder(java.net.URI.create(url)).timeout(java.time.Duration.ofSeconds(60))
                .header("Content-Type", "application/json")
                .header(bearer ? "Authorization" : "x-api-key", bearer ? "Bearer " + secret : secret);
        if (anthropic) req.header("anthropic-version", "2023-06-01");
        var res = HTTP.send(req.POST(java.net.http.HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body))).build(), java.net.http.HttpResponse.BodyHandlers.ofString());
        if (res.statusCode() < 200 || res.statusCode() >= 300) throw new java.io.IOException("HTTP " + res.statusCode());
        var json = JSON.readTree(res.body());
        if (!(anthropic ? json.path("content").isArray() : json.path("choices").isArray())) throw new java.io.IOException("推理响应格式无效");
    }

    private com.superagent.core.chat.RunCredential credentialFor(ApiKey key, String cli) {
        String protocol = com.superagent.core.provider.ProviderCatalog.find(cli)
                .map(e -> e.access().protocol()).orElse("openai");
        String base = "anthropic".equals(protocol) ? key.anthropicBaseUrl() : openaiRoot(key.openaiBaseUrl());
        if (base == null || base.isBlank()) throw new IllegalArgumentException("这条 Key 没有 " + protocol + " 端点");
        return new com.superagent.core.chat.RunCredential("pool:" + key.id(), base,
                cipher.decrypt(key.keyCipher()), "openai".equals(protocol) || key.anthropicBearer());
    }


    /** A model's last inference result through its CLI. Anything not known to work is failing. */
    private ApiKeyDto.Discovered discovered(String id, String source, ApiKey k) {
        ModelState st = modelHealth.getOrDefault(k.id(), java.util.Map.of()).getOrDefault(id, ModelState.UNCHECKED);
        return new ApiKeyDto.Discovered(id, cliOf(id), source, st.status(), k.name(), st.error());
    }

    private record ModelState(String status, String error) {
        static final ModelState UNCHECKED = new ModelState(ApiKey.ERROR, "尚未完成可用性检查");
    }

    private ModelState stateOf(String cli, String modelId) {
        if (providerModels == null || cli == null) {
            return ModelState.UNCHECKED;
        }
        return providerModels.findByKey(cli).map(p -> {
            try {
                // Read the field by name: the full DTO carries an Instant, which a plain ObjectMapper
                // cannot deserialize, and the swallowed error would make every model look unchecked.
                com.fasterxml.jackson.databind.JsonNode root = JSON.readTree(
                        p.modelsJson() == null ? "[]" : p.modelsJson());
                for (com.fasterxml.jackson.databind.JsonNode m : root) {
                    if (modelId.equals(m.path("id").asText())) {
                        String status = m.path("inferStatus").asText(null);
                        String error = m.path("inferError").asText(null);
                        return status == null || status.isBlank() ? ModelState.UNCHECKED
                                : new ModelState(status, error == null || error.isBlank() ? null : error);
                    }
                }
                return ModelState.UNCHECKED;
            } catch (Exception e) {
                log.warn("cannot read model status for {} on {}: {}", modelId, cli, e.getMessage());
                return ModelState.UNCHECKED;
            }
        }).orElse(ModelState.UNCHECKED);
    }

    private ApiKey require(String id) {
        return store.find(id).orElseThrow(() -> new NotFoundException("API Key 不存在：" + id));
    }

    private static String name(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("给这条 Key 起个名字");
        }
        return raw.strip();
    }

    private static String base(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String url = raw.strip().replaceAll("/+$", "");
        java.net.URI uri;
        try {
            uri = java.net.URI.create(url);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("地址不合法：" + raw);
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(java.util.Locale.ROOT);
        if ((!scheme.equals("http") && !scheme.equals("https")) || uri.getHost() == null || uri.getHost().isBlank()) {
            throw new IllegalArgumentException("地址必须是 http:// 或 https:// 开头的完整地址");
        }
        if (uri.getUserInfo() != null) {
            // Credentials in the URL would be sent with the key and are easy to smuggle past a review.
            throw new IllegalArgumentException("访问地址里不要带用户名或密码");
        }
        return url;
    }

    private ApiKeyDto toDto(ApiKey k) {
        return new ApiKeyDto(k.id(), k.name(), k.openaiBaseUrl(), k.anthropicBaseUrl(), hint(k.keyCipher()),
                k.anthropicBearer(), k.enabled(), k.priority(), k.status(), k.lastError(), k.checkedAt());
    }

    /** Enough to recognise a key in the list; never the key itself. */
    private String hint(String keyCipher) {
        try {
            String key = cipher.decrypt(keyCipher);
            if (key.length() <= 6) {
                return "••••";
            }
            return key.substring(0, 3) + "…" + key.substring(key.length() - 4);
        } catch (RuntimeException e) {
            return "••••";
        }
    }
}
