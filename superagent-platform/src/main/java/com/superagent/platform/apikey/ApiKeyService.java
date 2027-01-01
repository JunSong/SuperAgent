package com.superagent.platform.apikey;

import com.superagent.api.apikey.ApiKeyDto;
import com.superagent.core.apikey.ApiKey;
import com.superagent.core.apikey.ApiKeyModel;
import com.superagent.core.apikey.ApiKeyModelStore;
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
 * priority order, so one working key keeps the company running. MiniMax Code speaks the Anthropic-compatible
 * protocol, so it takes the key's Anthropic address, or the matching {@code /anthropic} address of a MiniMax
 * OpenAI URL when that is the only one filled in.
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
    /** Where the models each key lists are recorded (the available-models record); in memory when none is wired. */
    private ApiKeyModelStore models = new MemoryModels();
    /** Companies whose model list is being re-read right now, and how many re-reads are queued for them. */
    private final java.util.Set<String> refreshing = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private final java.util.concurrent.ConcurrentMap<String, java.util.concurrent.atomic.AtomicInteger> queued =
            new java.util.concurrent.ConcurrentHashMap<>();
    /** How far a key's model refresh has got (checking=false once done, or if none is running). */
    public record CheckProgress(boolean checking, int total, int done) { }
    private final java.util.concurrent.ExecutorService modelChecks = java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "api-key-models"); t.setDaemon(true); return t;
    });

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setModels(ApiKeyModelStore models) {
        this.models = models;
    }

    /** No database (unit tests): the record lives in memory for the life of the service. */
    private static final class MemoryModels implements ApiKeyModelStore {
        private final java.util.Map<String, List<ApiKeyModel>> byKey = new java.util.concurrent.ConcurrentHashMap<>();
        @Override public void replaceKey(String keyId, List<ApiKeyModel> list) { byKey.put(keyId, List.copyOf(list)); }
        @Override public void deleteKey(String keyId) { byKey.remove(keyId); }
        @Override public List<ApiKeyModel> list() { return byKey.values().stream().flatMap(List::stream).toList(); }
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

    private com.superagent.core.audit.AuditRecorder audit; // null in tests: nothing to record

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setAudit(com.superagent.core.audit.AuditRecorder audit) {
        this.audit = audit;
    }

    public ApiKeyService(ApiKeyStore store, SecretCipher cipher) {
        this.store = store;
        this.cipher = cipher;
    }

    public List<ApiKeyDto> list() {
        return store.list().stream().map(this::toDto).toList();
    }

    /** How many models each key lists, from the recorded available-models list (no network call). */
    public java.util.Map<String, Long> modelCounts() {
        java.util.Map<String, java.util.Set<String>> byKey = new java.util.HashMap<>();
        for (ApiKeyModel m : models.list()) {
            byKey.computeIfAbsent(m.keyId(), k -> new java.util.HashSet<>()).add(m.modelId());
        }
        java.util.Map<String, Long> counts = new java.util.HashMap<>();
        byKey.forEach((k, v) -> counts.put(k, (long) v.size()));
        return counts;
    }

    /**
     * The models the company's enabled keys list (the recorded available-models list), one entry per key that lists
     * each model. Each is given the CLI its vendor owns, so the Models page can say where it would run.
     */
    public List<ApiKeyDto.Discovered> discover() {
        java.util.Map<String, ApiKey> keys = new java.util.HashMap<>();
        for (ApiKey k : store.list()) {
            if (k.enabled()) {
                keys.put(k.id(), k);
            }
        }
        return models.list().stream().filter(m -> keys.containsKey(m.keyId()))
                .map(m -> new ApiKeyDto.Discovered(m.modelId(), m.cli(), m.source(), ApiKey.OK,
                        keys.get(m.keyId()).name(), null))
                .toList();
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

    private List<String> fetchModels(String url, String key, boolean bearer, java.util.List<String> errors, String which) {
        try {
            // Admin-entered endpoints: never let one point the key at the server's own network.
            guard().check(url);
            java.net.http.HttpRequest request = java.net.http.HttpRequest.newBuilder(java.net.URI.create(url))
                    .timeout(java.time.Duration.ofSeconds(20))
                    .header(bearer ? "Authorization" : "x-api-key", bearer ? "Bearer " + key : key)
                    .GET().build();
            java.net.http.HttpResponse<String> res = HTTP.send(request, java.net.http.HttpResponse.BodyHandlers.ofString());
            if (res.statusCode() != 200) {
                errors.add(which + "：HTTP " + res.statusCode());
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
            errors.add(which + "：" + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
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
        return create(req, null);
    }

    /** {@code actor}: who added it; the key itself is recorded masked. */
    public ApiKeyDto create(ApiKeyDto.Save req, String actor) {
        String key = req.apiKey() == null ? "" : req.apiKey().strip();
        if (key.isEmpty()) {
            throw new IllegalArgumentException("API Key 不能为空");
        }
        String cliTarget = cliTarget(req.cliTarget());
        boolean codebuddy = ApiKey.CLI_CODEBUDDY.equals(cliTarget);
        String openai = codebuddy ? null : base(req.openaiBaseUrl());
        String anthropic = codebuddy ? null : base(req.anthropicBaseUrl());
        String codebuddyBase = codebuddy ? base(req.codebuddyBaseUrl()) : null;
        Instant now = Instant.now();
        int next = store.list().stream().mapToInt(ApiKey::priority).max().orElse(0) + 1;
        ApiKey saved = store.save(new ApiKey(UUID.randomUUID().toString(), name(req.name()), openai,
                anthropic, cipher.encrypt(key), codebuddy ? false : Boolean.TRUE.equals(req.anthropicBearer()),
                req.enabled() == null || req.enabled(), next, ApiKey.UNKNOWN, null, null, now, now,
                cliTarget, codebuddyBase));
        if (saved.enabled()) {
            refreshModelsInBackground(); // a new key: the available models are re-read
        }
        recordKey(actor, "provider.key.create", saved, "key " + mask(key));
        return toDto(saved);
    }

    public synchronized ApiKeyDto update(String id, ApiKeyDto.Save req) {
        return update(id, req, null);
    }

    /** {@code actor}: who changed it; a replaced key is recorded masked. */
    public synchronized ApiKeyDto update(String id, ApiKeyDto.Save req, String actor) {
        ApiKey current = require(id);
        String keyCipher = current.keyCipher();
        String cliTarget = current.cliTarget(); // a key's CLI target is fixed once created
        boolean codebuddy = current.isCodeBuddy();
        String openai = codebuddy ? null : base(req.openaiBaseUrl());
        String anthropic = codebuddy ? null : base(req.anthropicBaseUrl());
        String codebuddyBase = codebuddy ? base(req.codebuddyBaseUrl()) : null;
        boolean newKey = req.apiKey() != null && !req.apiKey().isBlank();
        boolean moved = !java.util.Objects.equals(openai, current.openaiBaseUrl())
                || !java.util.Objects.equals(anthropic, current.anthropicBaseUrl())
                || !java.util.Objects.equals(codebuddyBase, current.codebuddyBaseUrl());
        boolean enabledChanged = req.enabled() != null && req.enabled() != current.enabled();
        if (newKey) {
            keyCipher = cipher.encrypt(req.apiKey().strip());
        }
        ApiKey saved = store.save(new ApiKey(current.id(), name(req.name()), openai,
                anthropic, keyCipher,
                codebuddy ? false : (req.anthropicBearer() == null ? current.anthropicBearer() : req.anthropicBearer()),
                req.enabled() == null ? current.enabled() : req.enabled(), current.priority(), ApiKey.UNKNOWN, null,
                null, current.createdAt(), Instant.now(), cliTarget, codebuddyBase));
        if (newKey || moved || enabledChanged) {
            if (saved.enabled()) {
                refreshModelsInBackground(); // another key or endpoint: the available models are re-read
            } else {
                models.deleteKey(id);
            }
        }
        recordKey(actor, "provider.key.update", saved, newKey ? "key " + mask(req.apiKey()) : "settings updated");
        return toDto(saved);
    }

    public synchronized void delete(String id) {
        delete(id, null);
    }

    /** {@code actor}: who removed it. */
    public synchronized void delete(String id, String actor) {
        ApiKey key = require(id);
        store.delete(id);
        models.deleteKey(id); // the models this key reached are gone from the available list
        recordKey(actor, "provider.key.delete", key, "deleted");
    }

    public synchronized ApiKeyDto setEnabled(String id, boolean enabled) {
        return setEnabled(id, enabled, null);
    }

    /** {@code actor}: who enabled or disabled it. */
    public synchronized ApiKeyDto setEnabled(String id, boolean enabled, String actor) {
        ApiKey current = require(id);
        ApiKey saved = store.save(current.withEnabled(enabled));
        if (current.enabled() != enabled) {
            if (!enabled) {
                models.deleteKey(id);
            } else {
                refreshModelsInBackground();
            }
            recordKey(actor, enabled ? "provider.key.enable" : "provider.key.disable", saved, "enabled=" + enabled);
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
        boolean codebuddy = ApiKey.CLI_CODEBUDDY.equals(providerKey);
        boolean minimax = com.superagent.core.provider.ProviderCatalog.MINIMAX.equals(providerKey);
        String protocol = com.superagent.core.provider.ProviderCatalog.find(providerKey)
                .map(e -> e.access().protocol()).orElse(null);
        if (!codebuddy && !minimax && !"openai".equals(protocol) && !"anthropic".equals(protocol)) {
            return java.util.Optional.empty(); // this CLI speaks a protocol the shared pool doesn't
        }
        java.util.List<ApiKey> keys = store.list().stream()
                .filter(k -> k.enabled() && (codebuddy ? k.isCodeBuddy() : !k.isCodeBuddy()))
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
            // CodeBuddy's model list is its own built-in catalogue, not fetched from /models. The model name is
            // compared ignoring case, since a page or CLI may write "qwen3.5-plus" for the "Qwen3.5-Plus" a key listed.
            // MiniMax models are recorded from the OpenAI or Anthropic /models list, never under source "minimax".
            if (!codebuddy && model != null && !model.isBlank() && (!ApiKey.OK.equals(k.status()) ||
                    models.list().stream().noneMatch(m -> m.keyId().equals(k.id()) && m.modelId() != null
                            && m.modelId().equalsIgnoreCase(model.strip())
                            && listsFor(protocol, minimax, m.source())))) {
                continue;
            }
            String base = codebuddy ? k.codebuddyBaseUrl()
                    : minimax ? minimaxBase(k)
                    : ("openai".equals(protocol) ? openaiRoot(k.openaiBaseUrl()) : k.anthropicBaseUrl());
            if (!codebuddy && (base == null || base.isBlank())) {
                continue;
            }
            boolean bearer = !codebuddy && (minimax ? k.anthropicBearer()
                    : ("openai".equals(protocol) || k.anthropicBearer()));
            try {
                String secret = cipher.decrypt(k.keyCipher());
                String served = codebuddy ? com.superagent.core.provider.ProviderCatalog.OTHER
                        : minimax ? com.superagent.core.provider.ProviderCatalog.MINIMAX : protocol;
                return java.util.Optional.of(new PoolCredential(k.id(), served,
                        new com.superagent.core.chat.RunCredential("pool:" + k.id(), base, secret, bearer)));
            } catch (RuntimeException e) {
                // unreadable key (the master key changed): try the next one
            }
        }
        return java.util.Optional.empty();
    }

    private static boolean listsFor(String protocol, boolean minimax, String source) {
        if (protocol != null && protocol.equals(source)) {
            return true;
        }
        return minimax && ("openai".equals(source) || "anthropic".equals(source));
    }

    /** MiniMax Code calls {@code /v1/messages} on the Anthropic-compatible root. */
    static String minimaxBase(ApiKey key) {
        if (key.anthropicBaseUrl() != null && !key.anthropicBaseUrl().isBlank()) {
            return key.anthropicBaseUrl().strip().replaceAll("/+$", "");
        }
        return minimaxAnthropicFromOpenAi(key.openaiBaseUrl());
    }

    /**
     * A MiniMax OpenAI URL ({@code https://api.minimax.cn/v1}) maps to the same host's Anthropic root
     * ({@code https://api.minimax.cn/anthropic}). Other OpenAI URLs are left alone.
     */
    static String minimaxAnthropicFromOpenAi(String openai) {
        if (openai == null || openai.isBlank()) {
            return null;
        }
        try {
            java.net.URI uri = java.net.URI.create(openai.strip());
            String host = uri.getHost();
            if (host == null) {
                return null;
            }
            String h = host.toLowerCase(java.util.Locale.ROOT);
            if (!(h.contains("minimax") || h.equals("minimaxi.com") || h.endsWith(".minimaxi.com"))) {
                return null;
            }
            String scheme = uri.getScheme() == null || uri.getScheme().isBlank() ? "https" : uri.getScheme();
            return scheme + "://" + uri.getRawAuthority() + "/anthropic";
        } catch (RuntimeException e) {
            return null;
        }
    }

    public boolean hasPoolCredential(String providerKey) {
        return pool(providerKey, null, null).isPresent();
    }

    /**
     * Checks an endpoint of the pool's own before a call made with its key (the knowledge base's embeddings): the
     * pool's guard — an admin-entered internal model gateway is allowed, link-local / cloud metadata and other
     * schemes are refused.
     */
    public java.net.URI checkEndpoint(String url) {
        return guard().check(url);
    }

    /**
     * The best enabled key with an OpenAI-compatible endpoint, for calls that aren't a CLI run (the knowledge base's
     * embeddings): ok keys first, then unknown, then failing; priority order inside each group.
     */
    public java.util.Optional<PoolCredential> openAiCredential() {
        java.util.List<ApiKey> keys = store.list().stream().filter(ApiKey::enabled)
                .sorted(java.util.Comparator.comparingInt((ApiKey k) -> rank(k.status()))
                        .thenComparingInt(ApiKey::priority))
                .toList();
        for (ApiKey k : keys) {
            String base = openaiRoot(k.openaiBaseUrl());
            if (base == null || base.isBlank()) {
                continue;
            }
            try {
                String secret = cipher.decrypt(k.keyCipher());
                return java.util.Optional.of(new PoolCredential(k.id(), "openai",
                        new com.superagent.core.chat.RunCredential("pool:" + k.id(), base, secret, true)));
            } catch (RuntimeException e) {
                // unreadable key (the master key changed): try the next one
            }
        }
        return java.util.Optional.empty();
    }

    /** A completed key check, rather than a merely enabled or failing pool entry. */
    public boolean hasHealthyPoolCredential(String providerKey) {
        return pool(providerKey, null, null).flatMap(c -> store.find(c.keyId()))
                .filter(k -> k.enabled() && ApiKey.OK.equals(k.status())).isPresent();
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
        java.util.Set<String> withModels = new java.util.HashSet<>();
        for (ApiKeyModel m : models.list()) {
            withModels.add(m.keyId());
        }
        boolean codebuddyMissingModels = false;
        for (ApiKey k : store.list()) {
            if (!k.enabled()) {
                continue;
            }
            try {
                store.save(checkOne(k));
                // A CodeBuddy key created before its built-in catalogue was recorded (or whose record was cleared)
                // gets its models back on the next check, without the admin having to re-save the key.
                if (k.isCodeBuddy() && !withModels.contains(k.id())) {
                    codebuddyMissingModels = true;
                }
            } catch (RuntimeException e) {
                log.warn("key {} check failed: {}", k.id(), e.getMessage());
            }
        }
        if (codebuddyMissingModels) {
            refreshModelsInBackground();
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
        // CodeBuddy has no /models endpoint to probe; its key is validated by a real CLI turn
        // (ProviderInferenceProbe.checkCodeBuddy). A readable key is enough to mark it usable here.
        if (k.isCodeBuddy()) {
            return k.withStatus(ApiKey.OK, null, Instant.now());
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
        return probeKey(req.apiKey(), req.openaiBaseUrl(), req.anthropicBaseUrl(), req.anthropicBearer(),
                req.cliTarget(), req.codebuddyBaseUrl());
    }

    /**
     * The edit dialog's Test: a typed key is tried as given, an empty one stands for the saved key — so changing only
     * the endpoints is still tested before it is saved.
     */
    public ApiKeyDto.TestResult testSaved(String id, ApiKeyDto.Save req) {
        String typed = req.apiKey() == null ? "" : req.apiKey().strip();
        String cliTarget = cliTarget(req.cliTarget());
        if (!typed.isEmpty()) {
            return probeKey(typed, req.openaiBaseUrl(), req.anthropicBaseUrl(), req.anthropicBearer(),
                    cliTarget, req.codebuddyBaseUrl());
        }
        String secret;
        try {
            secret = cipher.decrypt(require(id).keyCipher());
        } catch (RuntimeException e) {
            return new ApiKeyDto.TestResult(false, "已保存的 Key 无法读取（主密钥可能已更换）");
        }
        return probeKey(secret, req.openaiBaseUrl(), req.anthropicBaseUrl(), req.anthropicBearer(),
                cliTarget, req.codebuddyBaseUrl());
    }

    private ApiKeyDto.TestResult probeKey(String key, String openaiBase, String anthropicBase, Boolean bearer,
                                          String rawCliTarget, String codebuddyBase) {
        String secret = key == null ? "" : key.strip();
        if (secret.isEmpty()) {
            return new ApiKeyDto.TestResult(false, "还没有填写 API Key");
        }
        String cliTarget = cliTarget(rawCliTarget);
        if (ApiKey.CLI_CODEBUDDY.equals(cliTarget)) {
            // CodeBuddy's key is validated by a real CLI turn, not an HTTP endpoint. Only check the address syntax.
            try {
                base(codebuddyBase);
            } catch (IllegalArgumentException e) {
                return new ApiKeyDto.TestResult(false, e.getMessage());
            }
            return new ApiKeyDto.TestResult(true, null);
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
        if (added > 0) {
            refreshModelsInBackground();
        }
        return new ApiKeyDto.ImportResult(found, added, kept);
    }


    /** The models this key lists, as recorded when its key was last read (its detail page). */
    public List<ApiKeyDto.Discovered> models(String id) {
        ApiKey k = require(id);
        return models.list().stream().filter(m -> m.keyId().equals(id))
                .map(m -> new ApiKeyDto.Discovered(m.modelId(), m.cli(), m.source(), ApiKey.OK, k.name(), null))
                .toList();
    }

    /**
     * Re-reads the enabled keys' model lists in the background (their endpoints' {@code /models}; no model is
     * probed) and records them as the company's available models. Returns what this key lists now.
     */
    public List<ApiKeyDto.Discovered> refreshModelsNow(String id) {
        ApiKey key = require(id);
        if (key.enabled()) {
            refreshModelsInBackground();
        }
        return models(id);
    }

    /** Whether the company's available models are being re-read right now. */
    public boolean modelsChecking(String id) {
        require(id);
        return refreshing.contains(com.superagent.core.tenant.TenantContext.require());
    }

    /** How far the refresh has got (checking=false once it is done, or if none is running). */
    public CheckProgress progress(String id) {
        require(id);
        return new CheckProgress(modelsChecking(id), 0, 0);
    }

    /**
     * Re-reads every enabled key's model list in the background and replaces its rows; a disabled key or a deleted
     * one keeps none. One thread, one pass at a time: several quick edits coalesce into the queued passes.
     */
    private void refreshModelsInBackground() {
        java.util.Optional<String> company = com.superagent.core.tenant.TenantContext.current();
        if (company.isEmpty()) {
            return;
        }
        String id = company.get();
        refreshing.add(id);
        queued.computeIfAbsent(id, c -> new java.util.concurrent.atomic.AtomicInteger()).incrementAndGet();
        modelChecks.execute(com.superagent.core.tenant.TenantContext.wrap(() -> {
            try {
                refreshAllModels();
            } catch (RuntimeException e) {
                log.warn("API key model refresh failed: {}", e.getMessage());
            } finally {
                java.util.concurrent.atomic.AtomicInteger left = queued.get(id);
                if (left != null && left.decrementAndGet() <= 0) {
                    refreshing.remove(id);
                }
            }
        }));
    }

    /** Re-reads the enabled keys' {@code /models} lists (union across keys) and records them; nothing is probed. */
    private void refreshAllModels() {
        java.util.Set<String> live = new java.util.HashSet<>();
        for (ApiKey k : store.list()) {
            if (!k.enabled()) {
                models.deleteKey(k.id());
                continue;
            }
            live.add(k.id());
            Fetched f = fetchKeyModels(k);
            if (f.error() != null) {
                // The endpoints couldn't be read: keep the last recorded list, and say the key is failing.
                store.save(k.withStatus(ApiKey.ERROR, f.error(), Instant.now()));
            } else {
                models.replaceKey(k.id(), f.models());
                store.save(k.withStatus(ApiKey.OK, null, Instant.now()));
            }
        }
        // Rows left by keys that no longer exist (deleted while a refresh was in flight).
        for (ApiKeyModel m : models.list()) {
            if (!live.contains(m.keyId()) && store.find(m.keyId()).isEmpty()) {
                models.deleteKey(m.keyId());
            }
        }
    }

    private record Fetched(List<ApiKeyModel> models, String error) {
    }

    /** What a key's configured endpoints list now, one row per (model, protocol); no inference call is made. */
    private Fetched fetchKeyModels(ApiKey k) {
        String secret;
        try {
            secret = cipher.decrypt(k.keyCipher());
        } catch (RuntimeException e) {
            return new Fetched(List.of(), "Key 无法解密（主密钥可能已更换）");
        }
        // CodeBuddy's models come from its built-in catalogue, not an HTTP /models endpoint.
        if (k.isCodeBuddy()) {
            java.util.List<ApiKeyModel> builtIn = new java.util.ArrayList<>();
            for (String id : com.superagent.platform.provider.ProviderModelFetcher.CODEBUDDY_MODELS) {
                builtIn.add(new ApiKeyModel(k.id(), id, "codebuddy", com.superagent.core.provider.ProviderCatalog.OTHER));
            }
            return new Fetched(builtIn, null);
        }
        java.util.Map<String, ApiKeyModel> out = new java.util.LinkedHashMap<>();
        java.util.List<String> errors = new java.util.ArrayList<>();
        if (k.openaiBaseUrl() != null && !k.openaiBaseUrl().isBlank()) {
            for (String m : fetchModels(openaiModelsUrl(k.openaiBaseUrl()), secret, true, errors, "OpenAI")) {
                out.putIfAbsent(m + "|openai", new ApiKeyModel(k.id(), m, cliOf(m), "openai"));
            }
        }
        if (k.anthropicBaseUrl() != null && !k.anthropicBaseUrl().isBlank()) {
            for (String m : fetchModels(anthropicModelsUrl(k.anthropicBaseUrl()), secret, k.anthropicBearer(),
                    errors, "Anthropic")) {
                out.putIfAbsent(m + "|anthropic", new ApiKeyModel(k.id(), m, cliOf(m), "anthropic"));
            }
        }
        if (out.isEmpty() && !errors.isEmpty()) {
            return new Fetched(List.of(), String.join("；", errors));
        }
        return new Fetched(new java.util.ArrayList<>(out.values()), null);
    }

    private com.superagent.core.chat.RunCredential credentialFor(ApiKey key, String cli) {
        String protocol = com.superagent.core.provider.ProviderCatalog.find(cli)
                .map(e -> e.access().protocol()).orElse("openai");
        boolean minimax = com.superagent.core.provider.ProviderCatalog.MINIMAX.equals(protocol);
        String base = minimax ? minimaxBase(key)
                : "anthropic".equals(protocol) ? key.anthropicBaseUrl() : openaiRoot(key.openaiBaseUrl());
        if (base == null || base.isBlank()) throw new IllegalArgumentException("这条 Key 没有 " + protocol + " 端点");
        return new com.superagent.core.chat.RunCredential("pool:" + key.id(), base,
                cipher.decrypt(key.keyCipher()),
                minimax ? key.anthropicBearer() : ("openai".equals(protocol) || key.anthropicBearer()));
    }

    private ApiKey require(String id) {
        return store.find(id).orElseThrow(() -> new NotFoundException("API Key 不存在：" + id));
    }

    /** The key itself is never recorded: only its last four characters. */
    private void recordKey(String actor, String action, ApiKey key, String detail) {
        if (audit == null || actor == null || key == null) {
            return;
        }
        audit.record(actor, action, "provider_key", key.id(), key.name(), detail);
    }

    private static String mask(String key) {
        String k = key == null ? "" : key.strip();
        return k.length() <= 4 ? "****" : "****" + k.substring(k.length() - 4);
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
                k.anthropicBearer(), k.enabled(), k.priority(), k.status(), k.lastError(), k.checkedAt(),
                k.cliTarget(), k.codebuddyBaseUrl());
    }

    /** Only {@code null} (generic pool) and {@code codebuddy} are valid CLI targets. */
    private static String cliTarget(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String v = raw.strip().toLowerCase(java.util.Locale.ROOT);
        if (ApiKey.CLI_CODEBUDDY.equals(v)) {
            return ApiKey.CLI_CODEBUDDY;
        }
        throw new IllegalArgumentException("不支持的 Key 用途：" + raw);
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
