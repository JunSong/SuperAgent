package com.superagent.platform.provider;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.superagent.api.provider.ProviderModelDto;
import com.superagent.runtime.cli.QoderCliAgentRunner;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Fetches the models a CLI can actually run, from the CLI itself or the credentials it
 * uses — never from a hard-coded list:
 * <ul>
 *   <li><b>codex</b>: {@code codex debug models}, the catalogue behind Codex's own model picker
 *       (includes per-model reasoning-effort levels and defaults).</li>
 *   <li><b>claude</b>: {@code GET /v1/models} with the same API key / base URL Claude Code
 *       uses (from this process's environment). A gateway may serve other vendors' models
 *       and omit capability data; those cases are flagged rather than guessed.</li>
 * </ul>
 */
@Component
public class ProviderModelFetcher {

    /** Ids that are clearly not chat models (embeddings, speech, images, ...) or gateway test entries. */
    private static final Pattern NON_CHAT = Pattern.compile(
            "embed|tts|transcribe|realtime|image|rerank|intent-detect|whisper|moderation|dall-e|audio|speech|^mock-|^test-");
    private static final Pattern CLI_EFFORT_HELP = Pattern.compile("--effort\\s+<level>.*?\\(([a-z, ]+)\\)", Pattern.DOTALL);
    private static final List<String> EFFORT_ORDER = List.of("minimal", "low", "medium", "high", "xhigh", "max", "ultra");
    private static final int MAX_PAGES = 20;

    /** A fetched model list plus a human-readable description of where it came from. */
    public record Result(List<ProviderModelDto> models, String source) {
    }

    private final ProviderProbe probe;
    private final MachineCredentials machine;
    private static final ObjectMapper mapper = new ObjectMapper();
    // HTTP/1.1: over plain http the default HTTP/2 client first sends an h2c upgrade, which local relays
    // (claude-code-router and the like) accept the socket for and never answer — the request just times out.
    private final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(5)).build();

    public ProviderModelFetcher(ProviderProbe probe, MachineCredentials machine) {
        this.probe = probe;
        this.machine = machine;
    }

    /** Fetches the model list for a catalogue key; throws with a readable message on failure. */
    public Result fetch(String providerKey) throws IOException, InterruptedException {
        return fetch(providerKey, null);
    }

    /** The list as seen through {@code credential} (a relay may offer other models); null = the server's environment. */
    public Result fetch(String providerKey, com.superagent.core.chat.RunCredential credential)
            throws IOException, InterruptedException {
        return switch (providerKey) {
            case "codex" -> fetchCodex(credential);
            case "claude" -> fetchClaude(credential);
            case "deepseek", "glm", "kimi", "qwen", "grok" -> fetchVendor(providerKey, credential);
            case "codebuddy" -> fetchCodeBuddy(credential);
            case "gemini" -> fetchGemini(credential);
            case "minimax" -> fetchMinimax(credential);
            case "qoder" -> fetchQoder(credential);
            case "doubao" -> fetchDoubao();
            default -> throw new IOException("Model listing is not available for " + providerKey + " yet");
        };
    }

    /**
     * CodeBuddy has no fixed public OpenAI {@code /models} URL. When the credential carries a custom base URL,
     * try that; otherwise seed the built-in catalogue (canInfer comes from the CLI probe).
     */
    /**
     * CodeBuddy's documented built-in models (intl + China plans): the CLI reads no public {@code /models} URL on a
     * fixed base, so this is the seed list for the provider page and the API key's recorded models.
     */
    public static final List<String> CODEBUDDY_MODELS = List.of(
            "auto", "glm-5.2", "kimi-k2.6", "kimi-k2.7-code", "kimi-k2.7-code-highspeed",
            "minimax-m3", "deepseek-v4-flash", "deepseek-v4-pro", "deepseek-v4-flash-202605",
            "deepseek-v4-pro-202606");

    private Result fetchCodeBuddy(com.superagent.core.chat.RunCredential credential)
            throws IOException, InterruptedException {
        if (credential != null && credential.baseUrl() != null && !credential.baseUrl().isBlank()) {
            try {
                return fetchVendor("codebuddy", credential);
            } catch (IOException ignored) {
                // fall through to the built-in list
            }
        }
        if (credential == null) {
            throw new IOException("请先在 API Key 页配置 Key");
        }
        // Seed from CodeBuddy's documented built-ins (intl + China plans). Goes stale; probe marks which answer.
        List<ProviderModelDto> out = new ArrayList<>();
        for (String id : CODEBUDDY_MODELS) {
            out.add(new ProviderModelDto(id, null, List.of(), null, "none", null, true));
        }
        return new Result(out, "CodeBuddy built-in catalogue");
    }

    /**
     * Gemini CLI: {@code gemini --list-models -o json} under an isolated {@code GEMINI_CLI_HOME} so listing
     * never writes into the operator's real {@code ~/.gemini}.
     */
    private Result fetchGemini(com.superagent.core.chat.RunCredential credential)
            throws IOException, InterruptedException {
        if (credential == null) {
            throw new IOException("请先在 API Key 页配置 Key");
        }
        ProviderProbe.Cli bin = probe.require("gemini");
        {
            // A home of its own in the run's directory on the machine that runs it, gone when the listing ends.
            String home = com.superagent.core.process.Placeholders.run("home");
            java.util.Map<String, String> env = new java.util.LinkedHashMap<>();
            env.put("HOME", home);
            env.put("GEMINI_CLI_HOME", home);
            env.put("GEMINI_API_KEY", credential.apiKey());
            if (credential.baseUrl() != null && !credential.baseUrl().isBlank()) {
                env.put("GOOGLE_GEMINI_BASE_URL", credential.baseUrl().strip());
            }
            com.superagent.core.process.LaunchedProcess p = com.superagent.runtime.process.Processes.launcher().launch(
                    probe.spec(bin, List.of("--list-models", "-o", "json")).stderr(com.superagent.core.process.LaunchSpec.Output.DISCARD)
                            .env(env).stage(new com.superagent.core.process.StagedFile(home + "/.gemini/settings.json",
                                    "{\"mcpServers\":{}}".getBytes(StandardCharsets.UTF_8))));
            CompletableFuture<byte[]> stdout = CompletableFuture.supplyAsync(() -> readAll(p.stdout()));
            if (!p.waitFor(java.time.Duration.ofSeconds(60))) {
                p.kill();
                throw new IOException("gemini --list-models timed out after 60s");
            }
            if (p.exitCode() != 0) {
                throw new IOException("gemini --list-models exited with " + p.exitCode());
            }
            String out = new String(stdout.join(), StandardCharsets.UTF_8).strip();
            JsonNode root = mapper.readTree(out.isEmpty() ? "[]" : out);
            if (!root.isArray() && root.has("models")) {
                root = root.path("models");
            }
            List<ProviderModelDto> models = new ArrayList<>();
            if (root.isArray()) {
                for (JsonNode m : root) {
                    String id = m.path("id").asText(m.path("modelId").asText(m.path("name").asText("")));
                    if (id.isBlank() || NON_CHAT.matcher(id).find()) {
                        continue;
                    }
                    Integer ctx = m.path("contextLimits").path("inputTokens").isNumber()
                            ? m.path("contextLimits").path("inputTokens").asInt()
                            : (m.hasNonNull("context_window") ? m.get("context_window").asInt() : null);
                    models.add(new ProviderModelDto(id, textOrNull(m, "displayName"), List.of(), null, "none", ctx, true));
                }
            }
            if (models.isEmpty()) {
                throw new IOException("gemini --list-models returned no models");
            }
            models.sort(Comparator.comparing(ProviderModelDto::id));
            return new Result(models, "gemini --list-models");
        }
    }

    /**
     * MiniMax Code has no public OpenAI {@code /models} on a fixed base. Seed the built-ins from the CLI's
     * default catalogue (canInfer comes from the exec probe).
     */
    private Result fetchMinimax(com.superagent.core.chat.RunCredential credential)
            throws IOException, InterruptedException {
        if (credential == null) {
            throw new IOException("请先在 API Key 页配置 Key");
        }
        if (credential.baseUrl() != null && !credential.baseUrl().isBlank()) {
            try {
                return fetchVendor("minimax", credential);
            } catch (IOException ignored) {
                // fall through to built-ins
            }
        }
        List<ProviderModelDto> out = new ArrayList<>();
        for (String id : List.of("MiniMax-M3.1-Flash", "MiniMax-M2.1", "MiniMax-M2", "MiniMax-Text-01")) {
            out.add(new ProviderModelDto(id, null, List.of(), null, "none", null, true));
        }
        return new Result(out, "MiniMax Code built-in catalogue");
    }

    /**
     * Qoder CN: the account's own model list — {@code qoderclicn --list-models}. The CLI exits non-zero when it is
     * not authenticated, so this doubles as the key check. The list is per subscription, so there is no built-in
     * catalogue to fall back on.
     */
    private Result fetchQoder(com.superagent.core.chat.RunCredential credential) throws IOException, InterruptedException {
        if (credential == null) {
            throw new IOException("请先在 API Key 页配置 Key");
        }
        ProviderProbe.Cli bin = probe.require("qoderclicn");
        java.util.Map<String, String> env = qoderEnv(credential);
        String out;
        try {
            out = run(bin, List.of("--list-models"), 60, env, false);
        } catch (IOException e) {
            throw qoderFailure(e);
        }
        return new Result(qoderModels(out), "qoderclicn --list-models");
    }

    /**
     * Doubao's own catalogue: {@code doubao model list --json} under the account logged in on this machine —
     * no credential is involved (the Doubao Work login is the credential), so an unauthenticated CLI is the
     * only failure mode worth naming.
     */
    private Result fetchDoubao() throws IOException, InterruptedException {
        ProviderProbe.Cli bin = probe.require("doubao");
        String out;
        try {
            out = run(bin, List.of("model", "list", "--json"), 60, java.util.Map.of(), false);
        } catch (IOException e) {
            throw new IOException("豆包模型列表获取失败：先在装了豆包 CLI 的机器上运行 doubao login（扫码）再刷新。", e);
        }
        return new Result(doubaoModels(out), "doubao model list --json");
    }

    /** Models from {@code model list --json}: {@code result.models[]} with each model's own effort levels. */
    static List<ProviderModelDto> doubaoModels(String out) throws IOException {
        String text = out == null ? "" : out.strip();
        if (!text.isEmpty() && text.codePointAt(0) == 0xFEFF) { // a redirected capture can carry a BOM
            text = text.substring(1);
        }
        List<ProviderModelDto> models = new ArrayList<>();
        try {
            JsonNode root = mapper.readTree(text);
            for (JsonNode m : root.path("result").path("models")) {
                String id = m.path("id").asText(null);
                if (id == null || id.isBlank()) {
                    continue;
                }
                List<String> efforts = new ArrayList<>();
                for (JsonNode e : m.path("efforts")) {
                    String level = e.asText(null);
                    if (level != null && !level.isBlank()) {
                        efforts.add(level);
                    }
                }
                models.add(new ProviderModelDto(id, m.path("name").asText(null), List.copyOf(efforts),
                        m.path("default_effort").asText(null), "model", null, true));
            }
        } catch (java.io.IOException e) {
            throw new IOException("豆包 model list 的输出不是预期的 JSON", e);
        }
        return models;
    }

    /**
     * A token Qoder refused, said in the user's terms. The CLI's own text tells a shell user to unset the variable
     * and restart, which means nothing here: the token is the one added on the API Key page.
     */
    static IOException qoderFailure(IOException e) {
        String msg = e.getMessage() == null ? "" : e.getMessage();
        if (!msg.contains("Failed to authenticate") && !msg.contains("was rejected")) {
            return e;
        }
        return new IOException("Qoder 拒绝了这个令牌：确认它是 Qoder CN 的个人访问令牌（企业版在企业控制台生成，权限选"
                + "「Qoder CN-开发者-只读」），没有过期或被收回；企业专属版要在这个 Key 的访问地址里填组织控制台的地址"
                + "（https://<实例名>" + QoderCliAgentRunner.VPC_DOMAIN + "）。换一个新令牌后，删掉这个 Key 再添加。", e);
    }

    static java.util.Map<String, String> qoderEnv(com.superagent.core.chat.RunCredential credential) {
        return QoderCliAgentRunner.credentialEnv(credential);
    }

    /**
     * Model ids from {@code --list-models}: a JSON list when the CLI prints one, else the first cell of every
     * table row. Tolerant on purpose — the table's shape is the CLI's own, and a row that isn't an id is skipped
     * rather than offered as a model.
     */
    static List<ProviderModelDto> qoderModels(String out) {
        List<ProviderModelDto> models = new ArrayList<>();
        String text = out == null ? "" : out.strip();
        if (text.startsWith("{") || text.startsWith("[")) {
            try {
                JsonNode root = mapper.readTree(text);
                JsonNode list = root.isArray() ? root
                        : root.path("data").isArray() ? root.path("data")
                        : root.path("models").isArray() ? root.path("models") : null;
                if (list != null) {
                    for (JsonNode m : list) {
                        String id = m.isTextual() ? m.asText() : m.path("id").asText("");
                        if (!id.isBlank()) {
                            models.add(new ProviderModelDto(id, null, List.of(), null, "none", null, false));
                        }
                    }
                    return models;
                }
            } catch (Exception ignored) {
                // not JSON after all: fall through to the table
            }
        }
        java.util.Set<String> seen = new LinkedHashSet<>();
        for (String line : text.split("\\R")) {
            String id = firstCell(line.strip());
            if (id == null || !id.matches("[A-Za-z0-9][A-Za-z0-9._:/@+-]*")) {
                continue;
            }
            if (id.equalsIgnoreCase("model") || id.equalsIgnoreCase("models") || id.equalsIgnoreCase("模型")) {
                continue;   // the table's header
            }
            if (seen.add(id)) {
                models.add(new ProviderModelDto(id, null, List.of(), null, "none", null, false));
            }
        }
        return models;
    }

    /** The first cell of a table row: box-drawing borders, pipes or runs of spaces separate the columns. */
    private static String firstCell(String line) {
        if (line.isEmpty() || line.chars().anyMatch(c -> c == '─' || c == '━' || c == '┌' || c == '└' || c == '├')) {
            return null;   // a border row
        }
        String first = null;
        for (String cell : line.split("\\|")) {
            String c = cell.strip();
            if (!c.isEmpty() && !c.equals("-") && !c.equals("—")) {
                first = c;
                break;
            }
        }
        if (first == null) {
            first = line.strip().split("\\s{2,}", 2)[0].strip();   // columns separated by spaces
        }
        return first.isEmpty() ? null : first;
    }

    // --- the vendors reached by key: their OpenAI-style model list ---

    private Result fetchVendor(String providerKey, com.superagent.core.chat.RunCredential credential)
            throws IOException, InterruptedException {
        var entry = com.superagent.core.provider.ProviderCatalog.find(providerKey).orElseThrow();
        ApiAccess access = ApiAccess.of(entry, credential).orElseThrow(() -> new IOException("请先在 API Key 页配置 Key"));
        String url = access.modelsUrl(providerKey);
        HttpResponse<String> resp = http.send(access.authorizeBearer(HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(20)).GET()).build(), HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() == 404) {
            // A custom gateway usually serves the OpenAI catalog at /v1/models, while a vendor base may omit /v1.
            String v1 = v1ModelsUrl(url);
            if (v1 != null) {
                url = v1;
                resp = http.send(access.authorizeBearer(HttpRequest.newBuilder(URI.create(url))
                        .timeout(Duration.ofSeconds(20)).GET()).build(), HttpResponse.BodyHandlers.ofString());
            }
        }
        if (resp.statusCode() != 200) {
            throw new IOException("GET " + url + " returned HTTP " + resp.statusCode());
        }
        List<ProviderModelDto> out = new ArrayList<>();
        for (JsonNode m : mapper.readTree(resp.body()).path("data")) {
            String id = m.path("id").asText("");
            if (!id.isBlank() && !NON_CHAT.matcher(id).find()) {
                out.add(new ProviderModelDto(id, null, List.of(), null, "none", null, true));
            }
        }
        out.sort(Comparator.comparing(ProviderModelDto::id));
        return new Result(out, "GET " + url);
    }

    /** {@code http://host/models} → {@code http://host/v1/models}; null when the URL already carries a version. */
    private static String v1ModelsUrl(String url) {
        try {
            URI u = URI.create(url);
            String path = u.getPath() == null ? "" : u.getPath();
            if (path.endsWith("/models") && !path.contains("/v1/")) {
                return u.getScheme() + "://" + u.getRawAuthority() + "/v1/models";
            }
        } catch (RuntimeException ignored) {
            // not a URL: keep the original failure
        }
        return null;
    }

    // --- codex ---

    /**
     * Codex pointed at a relay / gateway: the endpoint's own list is the truth. Codex's built-in catalogue is
     * OpenAI's, so using it would hide what the relay actually serves — and nothing could be picked for a run
     * through it. The endpoint's ids keep the catalogue's metadata where the CLI knows them.
     */
    private Result fetchCodex(com.superagent.core.chat.RunCredential credential) throws IOException, InterruptedException {
        if (customBase("codex", credential)) {
            Result remote = fetchVendor("codex", credential);
            if (remote.models().isEmpty()) {
                // Some relays take no model list: fall back to what the CLI knows rather than leaving the page empty.
                try {
                    Result catalogue = fetchCodexCatalogue(credential);
                    return new Result(catalogue.models(), catalogue.source() + "（端点没有模型列表）");
                } catch (IOException e) {
                    return remote; // no CLI either: the caller keeps whatever it had
                }
            }
            return new Result(withCodexCatalogue(remote.models(), credential), remote.source());
        }
        return fetchCodexCatalogue(credential);
    }

    private List<ProviderModelDto> withCodexCatalogue(List<ProviderModelDto> models,
                                                      com.superagent.core.chat.RunCredential credential) {
        try {
            Map<String, ProviderModelDto> known = new HashMap<>();
            fetchCodexCatalogue(credential).models().forEach(m -> known.put(m.id(), m));
            return models.stream().map(m -> known.getOrDefault(m.id(), m)).toList();
        } catch (IOException e) {
            return models; // no CLI on this host to enrich from; the endpoint's list stands on its own
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return models;
        }
    }

    /** True when the credential points somewhere other than the provider's own default endpoint (a relay/gateway). */
    private static boolean customBase(String providerKey, com.superagent.core.chat.RunCredential credential) {
        if (credential == null || credential.baseUrl() == null || credential.baseUrl().isBlank()) {
            return false;
        }
        String fallback = com.superagent.core.provider.ProviderCatalog.find(providerKey)
                .map(e -> e.access().defaultBaseUrl()).orElse(null);
        return fallback == null || !stripSlash(credential.baseUrl()).equals(stripSlash(fallback));
    }

    private static String stripSlash(String url) {
        return url.strip().replaceAll("/+$", "");
    }

    private Result fetchCodexCatalogue(com.superagent.core.chat.RunCredential credential) throws IOException, InterruptedException {
        ProviderProbe.Cli codex = probe.require("codex");
        List<String> argv = new ArrayList<>(List.of("debug", "models"));
        if (credential != null) {
            // Like a run: a hand-set provider in the machine's config.toml (or a broken one) mustn't decide the list.
            argv.addAll(List.of("-c", "model_provider=\"openai\""));
        }
        JsonNode root = mapper.readTree(run(codex, argv, 60, java.util.Map.of(), credential == null));
        List<ProviderModelDto> out = new ArrayList<>();
        for (JsonNode m : root.path("models")) {
            if ("hide".equals(m.path("visibility").asText())) {
                continue; // internal models Codex keeps out of its own picker
            }
            List<String> efforts = new ArrayList<>();
            for (JsonNode level : m.path("supported_reasoning_levels")) {
                String e = level.isObject() ? level.path("effort").asText("") : level.asText("");
                if (!e.isBlank()) {
                    efforts.add(e);
                }
            }
            out.add(new ProviderModelDto(
                    m.path("slug").asText(),
                    textOrNull(m, "display_name"),
                    efforts,
                    textOrNull(m, "default_reasoning_level"),
                    efforts.isEmpty() ? "none" : "model",
                    m.hasNonNull("context_window") ? m.get("context_window").asInt() : null,
                    true));
        }
        return new Result(out, "codex debug models");
    }

    // --- claude ---

    private Result fetchClaude(com.superagent.core.chat.RunCredential credential) throws IOException, InterruptedException {
        java.util.Optional<ApiAccess> access = ApiAccess.anthropic(credential);
        List<String> cliEfforts = claudeCliEfforts();

        if (access.isEmpty()) {
            // Subscription (OAuth) login: no key to list the account's models with. The CLI's
            // documented aliases still work; say so rather than inventing a list.
            List<ProviderModelDto> aliases = new ArrayList<>();
            for (String alias : List.of("fable", "opus", "sonnet")) {
                aliases.add(new ProviderModelDto(alias, alias + " (alias)", cliEfforts, null,
                        cliEfforts.isEmpty() ? "none" : "cli", null, true));
            }
            return new Result(aliases, "claude --help aliases (no API key in the server environment)");
        }

        String base = access.get().base();
        boolean viaGateway = access.get().viaGateway();
        List<ProviderModelDto> out = new ArrayList<>();
        String afterId = null;
        for (int page = 0; page < MAX_PAGES; page++) {
            String url = base + "/v1/models?limit=1000"
                    + (afterId != null ? "&after_id=" + URLEncoder.encode(afterId, StandardCharsets.UTF_8) : "");
            HttpRequest.Builder req = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(20))
                    .header("anthropic-version", "2023-06-01")
                    .GET();
            access.get().authorize(req);
            HttpResponse<String> resp = http.send(req.build(), HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() != 200) {
                // Many relays don't serve a model list at all. The model Claude Code itself is configured to
                // run works by definition, so offer that one instead of leaving the provider with no models.
                Result fallback = cliModelFallback(cliEfforts,
                        "端点没有模型列表（GET /v1/models 返回 HTTP " + resp.statusCode() + "）");
                if (fallback != null) {
                    return fallback;
                }
                throw new IOException("GET /v1/models returned HTTP " + resp.statusCode());
            }
            JsonNode root = mapper.readTree(resp.body());
            for (JsonNode m : root.path("data")) {
                String id = m.path("id").asText("");
                if (id.isBlank() || NON_CHAT.matcher(id).find()) {
                    continue;
                }
                boolean nativeModel = id.startsWith("claude-");
                List<String> modelEfforts = effortsFromCapabilities(m.path("capabilities").path("effort"));
                List<String> efforts;
                String effortSource;
                if (!modelEfforts.isEmpty()) {
                    efforts = modelEfforts;
                    effortSource = "model";
                } else if (nativeModel && !cliEfforts.isEmpty()) {
                    efforts = cliEfforts;      // levels Claude Code accepts; this model's support isn't reported
                    effortSource = "cli";
                } else {
                    efforts = List.of();
                    effortSource = "none";
                }
                out.add(new ProviderModelDto(id, textOrNull(m, "display_name"), efforts, null, effortSource,
                        m.hasNonNull("max_input_tokens") ? m.get("max_input_tokens").asInt() : null, nativeModel));
            }
            if (!root.path("has_more").asBoolean(false) || !root.hasNonNull("last_id")) {
                break;
            }
            afterId = root.get("last_id").asText();
        }
        out.sort(Comparator.comparing((ProviderModelDto m) -> !m.nativeModel()).thenComparing(ProviderModelDto::id));
        if (out.isEmpty()) {
            Result fallback = cliModelFallback(cliEfforts, "端点的模型列表是空的");
            if (fallback != null) {
                return fallback;
            }
        }
        return new Result(out, viaGateway ? "GET /v1/models (ANTHROPIC_BASE_URL gateway)" : "GET /v1/models");
    }

    /**
     * The model Claude Code is configured to run, as the one model the endpoint is known to serve. Null when
     * nothing names a model — then the provider really has no models to offer.
     */
    private Result cliModelFallback(List<String> cliEfforts, String why) {
        String model = machine.claudeModel();
        if (model == null) {
            return null;
        }
        ProviderModelDto dto = new ProviderModelDto(model, model, cliEfforts, null,
                cliEfforts.isEmpty() ? "none" : "cli", null, false);
        return new Result(List.of(dto), "CLI 配置的模型 " + model + "（" + why + "）");
    }

    private static List<String> effortsFromCapabilities(JsonNode effort) {
        if (!effort.isObject() || !effort.path("supported").asBoolean(false)) {
            return List.of();
        }
        Set<String> levels = new LinkedHashSet<>();
        effort.fieldNames().forEachRemaining(name -> {
            if (!"supported".equals(name) && effort.path(name).path("supported").asBoolean(false)) {
                levels.add(name);
            }
        });
        List<String> ordered = new ArrayList<>(levels);
        ordered.sort(Comparator.comparingInt(l -> EFFORT_ORDER.indexOf(l) < 0 ? 99 : EFFORT_ORDER.indexOf(l)));
        return ordered;
    }

    /** Effort levels the installed Claude Code accepts, parsed from its own --help (empty if unavailable). */
    private List<String> claudeCliEfforts() {
        try {
            ProviderProbe.Cli claude = probe.find("claude").orElse(null);
            if (claude == null) {
                return List.of();
            }
            Matcher m = CLI_EFFORT_HELP.matcher(run(claude, List.of("--help"), 15, java.util.Map.of(), false));
            if (!m.find()) {
                return List.of();
            }
            return Arrays.stream(m.group(1).split(",")).map(String::trim).filter(s -> !s.isEmpty()).toList();
        } catch (IOException e) {
            return List.of();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return List.of();
        }
    }

    // --- helpers ---

    /**
     * Runs {@code cli} (no shell) on its machine and returns stdout. stdout is drained concurrently with the wait,
     * because a large output (codex's catalogue is ~600KB) would otherwise fill the pipe and hang. {@code env}: what
     * the CLI authenticates with, such as Qoder's personal access token.
     */
    private String run(ProviderProbe.Cli cli, List<String> args, int timeoutSeconds, java.util.Map<String, String> env,
                       boolean codexLogin) throws IOException, InterruptedException {
        com.superagent.core.process.LaunchedProcess p = com.superagent.runtime.process.Processes.launcher().launch(probe.spec(cli, args).env(env)
                .unsetEnv(codexLogin ? List.of("CODEX_API_KEY", "OPENAI_API_KEY") : List.of()));
        CompletableFuture<byte[]> stdout = CompletableFuture.supplyAsync(() -> readAll(p.stdout()));
        CompletableFuture<byte[]> stderr = CompletableFuture.supplyAsync(() -> readAll(p.stderr()));
        if (!p.waitFor(java.time.Duration.ofSeconds(timeoutSeconds))) {
            p.kill();
            throw new IOException(cli.command() + " timed out after " + timeoutSeconds + "s");
        }
        if (p.exitCode() != 0) {
            String why = new String(stderr.join(), StandardCharsets.UTF_8).strip();
            throw new IOException(String.join(" ", args) + " exited with " + p.exitCode()
                    + (why.isEmpty() ? "" : ": " + (why.length() > 300 ? why.substring(0, 300) : why)));
        }
        return new String(stdout.join(), StandardCharsets.UTF_8);
    }

    private static byte[] readAll(InputStream in) {
        try (in) {
            return in.readAllBytes();
        } catch (IOException e) {
            return new byte[0];
        }
    }

    private static String textOrNull(JsonNode node, String field) {
        return node.hasNonNull(field) && !node.get(field).asText().isBlank() ? node.get(field).asText() : null;
    }

    private static boolean blank(String s) {
        return s == null || s.isBlank();
    }
}
