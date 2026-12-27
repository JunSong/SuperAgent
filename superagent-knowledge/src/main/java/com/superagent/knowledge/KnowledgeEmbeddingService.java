package com.superagent.knowledge;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.superagent.core.provider.ModelRouter;
import com.superagent.core.settings.SystemSettingStore;
import com.superagent.platform.apikey.ApiKeyService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * The embedding model behind the built-in knowledge base's vectors: an OpenAI-compatible
 * {@code POST {base}/embeddings} call on the company's API key pool (the same endpoint and key the CLIs run on).
 * The admin only picks the model — by default the first embedding model the company's keys list — and vectors are on
 * as soon as both a model and a key are there; without them the built-in base is searched by text only.
 *
 * <p>A company may instead name an embedding service of its own ({@link KnowledgeEmbeddingEndpoint}): then the address,
 * model and key all come from there and the pool is not asked. With neither that nor a key in the pool, the model that
 * comes with the program serves them ({@link KnowledgeBuiltinEmbedding}), so one machine is enough.
 */
@Component
public class KnowledgeEmbeddingService {

    /** The system setting holding the chosen model id; absent or blank: the default (the first embedding model). */
    static final String SETTING = "knowledge.embedding";

    private static final ObjectMapper JSON = new ObjectMapper();
    /** For one request of up to {@link #PER_REQUEST} passages; a self-hosted model on a few CPU cores needs most of it. */
    private static final Duration TIMEOUT = Duration.ofSeconds(60);
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(10);
    /** Passages in one request to the endpoint. */
    static final int PER_REQUEST = 8;

    /** The model vectors run on. */
    public record Config(String model) {
    }

    /** The vectors and the input tokens the endpoint billed for them (0 when it doesn't say). */
    public record EmbeddingResult(List<float[]> vectors, long tokens) {
    }

    private final SystemSettingStore settings;
    private ApiKeyService keys; // optional: null in tests
    private ModelRouter models; // optional: null in tests
    private KnowledgeEmbeddingEndpoint endpoint; // optional: null in tests

    public KnowledgeEmbeddingService(SystemSettingStore settings) {
        this.settings = settings;
    }

    @Autowired(required = false)
    void setKeys(ApiKeyService keys) {
        this.keys = keys;
    }

    @Autowired(required = false)
    void setEndpoint(KnowledgeEmbeddingEndpoint endpoint) {
        this.endpoint = endpoint;
    }

    private KnowledgeBuiltinEmbedding builtin; // optional: null in tests

    @Autowired(required = false)
    void setBuiltin(KnowledgeBuiltinEmbedding builtin) {
        this.builtin = builtin;
    }

    /** Whether the model that comes with the program serves the vectors: nothing else can, and it is there. */
    public boolean usesBuiltin() {
        return builtin != null && own().isEmpty() && !poolCanServe() && builtin.available();
    }

    private boolean poolCanServe() {
        return poolModel() != null && keys != null && keys.openAiCredential().isPresent();
    }

    /** The company's own embedding service, when it saved one. */
    private Optional<KnowledgeEmbeddingEndpoint.Config> own() {
        return endpoint == null ? Optional.empty() : endpoint.config();
    }

    @Autowired(required = false)
    void setModels(ModelRouter models) {
        this.models = models;
    }

    /** The admin's pick; null when none is saved (the default is used). The old JSON form is not carried over. */
    public String chosenModel() {
        String stored = settings.all().get(SETTING);
        if (stored == null) {
            return null;
        }
        String clean = stored.strip();
        if (clean.isEmpty() || clean.startsWith("{")) {
            return null;
        }
        return clean;
    }

    /** The default model: the first embedding model the company's keys list; null when none. */
    public String defaultModel() {
        return availableModels().stream().findFirst().orElse(null);
    }

    /** The model vectors run on: the own service's, else the chosen one, else the default; null when there is none. */
    public String model() {
        var own = own();
        if (own.isPresent()) {
            return own.get().model();
        }
        return usesBuiltin() ? KnowledgeBuiltinEmbedding.MODEL : poolModel();
    }

    /** The model asked of the key pool: the chosen one, else the default. */
    private String poolModel() {
        String chosen = chosenModel();
        return chosen != null ? chosen : defaultModel();
    }

    /** The models the admin may choose from: the embedding models the company's API keys list. */
    public List<String> availableModels() {
        return models == null ? List.of() : models.embeddingModels();
    }

    /** Vectors are on when there is a model and an API key an embedding call could use. */
    public Optional<Config> config() {
        var own = own();
        if (own.isPresent()) {
            return Optional.of(new Config(own.get().model()));
        }
        if (usesBuiltin()) {
            return Optional.of(new Config(KnowledgeBuiltinEmbedding.MODEL));
        }
        String model = model();
        if (model == null || keys == null || keys.openAiCredential().isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(new Config(model));
    }

    public boolean enabled() {
        return config().isPresent();
    }

    /** Saves the chosen model; blank goes back to the default. */
    public void save(String model) {
        settings.put(SETTING, model == null || model.isBlank() ? null : model.strip());
    }

    /** One embedding. */
    public float[] embed(String text) {
        return embedAll(List.of(text)).vectors().get(0);
    }

    /**
     * The embedding of what someone searches with. A service is asked as for any text; the model that comes with the
     * program tells a search from what is searched, and ranks poorly when it isn't told.
     */
    public EmbeddingResult embedQuery(String text) {
        return usesBuiltin() ? new EmbeddingResult(builtin.embed(List.of(text), true), 0) : embedAll(List.of(text));
    }

    /**
     * Embeddings for several texts, in the same order. They go out a few at a time: a model the company runs itself on
     * CPUs takes seconds per passage, and one request with a whole backfill batch would outlast the timeout.
     */
    public EmbeddingResult embedAll(List<String> texts) {
        if (usesBuiltin()) {
            return new EmbeddingResult(texts.isEmpty() ? List.of() : builtin.embed(texts, false), 0);
        }
        String model = model();
        if (model == null) {
            throw new IllegalStateException("没有可用的 embedding 模型");
        }
        if (texts.isEmpty()) {
            return new EmbeddingResult(List.of(), 0);
        }
        var own = own();
        ApiKeyService.PoolCredential credential = own.isPresent() || keys == null ? null
                : keys.openAiCredential().orElse(null);
        if (own.isEmpty() && credential == null) {
            throw new IllegalStateException("没有可用的 API Key");
        }
        String key = own.isPresent() ? endpoint.key() : credential.credential().apiKey();
        // The pool owns the trust decision for its endpoint (an internal gateway is allowed, link-local / metadata is not).
        URI target = own.isPresent() ? endpoint.embeddingsUri(own.get())
                : keys.checkEndpoint(stripSlash(credential.credential().baseUrl()) + "/embeddings");
        List<float[]> vectors = new ArrayList<>(texts.size());
        long tokens = 0;
        for (int from = 0; from < texts.size(); from += PER_REQUEST) {
            EmbeddingResult part = requestSplit(target, key, model,
                    texts.subList(from, Math.min(texts.size(), from + PER_REQUEST)));
            vectors.addAll(part.vectors());
            tokens += part.tokens();
        }
        return new EmbeddingResult(vectors, tokens);
    }

    /**
     * One request; when the endpoint says the payload is too large (413) or rejects the batch (400), it is split in
     * half and each half tried, until a size goes through or one passage alone still fails. Some models cap the
     * whole batch's tokens rather than one passage.
     */
    private EmbeddingResult requestSplit(URI target, String key, String model, List<String> texts) {
        try {
            return request(target, key, model, texts);
        } catch (HttpStatusException e) {
            if (texts.size() <= 1 || (e.status != 400 && e.status != 413)) {
                throw e;
            }
            int mid = texts.size() / 2;
            EmbeddingResult left = requestSplit(target, key, model, texts.subList(0, mid));
            EmbeddingResult right = requestSplit(target, key, model, texts.subList(mid, texts.size()));
            List<float[]> vectors = new ArrayList<>(left.vectors());
            vectors.addAll(right.vectors());
            return new EmbeddingResult(vectors, left.tokens() + right.tokens());
        }
    }

    /** The endpoint answered with a non-2xx status; the status decides whether a smaller batch is worth a try. */
    private static final class HttpStatusException extends IllegalStateException {
        final int status;

        HttpStatusException(int status) {
            super("embedding 接口返回 " + status);
            this.status = status;
        }
    }

    /** One call to the embeddings endpoint. */
    private EmbeddingResult request(URI target, String key, String model, List<String> texts) {
        StringBuilder body = new StringBuilder("{\"model\":").append(quote(model)).append(",\"input\":[");
        for (int i = 0; i < texts.size(); i++) {
            body.append(i == 0 ? "" : ",").append(quote(texts.get(i)));
        }
        body.append("]}");
        HttpRequest.Builder request = HttpRequest.newBuilder(target)
                .timeout(TIMEOUT)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body.toString()));
        if (key != null && !key.isBlank()) {
            request.header("Authorization", "Bearer " + key);
        }
        HttpResponse<String> response;
        try {
            HttpClient http = HttpClient.newBuilder().connectTimeout(CONNECT_TIMEOUT)
                    .followRedirects(HttpClient.Redirect.NEVER).build();
            response = http.send(request.build(), HttpResponse.BodyHandlers.ofString());
        } catch (Exception e) {
            throw new IllegalStateException("embedding 请求失败：" + e.getMessage(), e);
        }
        if (response.statusCode() / 100 != 2) {
            // The status only: the body may echo back what was sent, and errors travel as far as the page.
            throw new HttpStatusException(response.statusCode());
        }
        return parse(response.body(), texts.size());
    }

    private static EmbeddingResult parse(String body, int expected) {
        try {
            JsonNode root = JSON.readTree(body);
            JsonNode data = root.path("data");
            if (!data.isArray() || data.size() != expected) {
                throw new IllegalStateException("embedding 返回的条数与请求不一致");
            }
            long tokens = root.path("usage").path("prompt_tokens").asLong(
                    root.path("usage").path("total_tokens").asLong(0));
            List<float[]> out = new ArrayList<>(expected);
            for (JsonNode item : data) {
                JsonNode vector = item.path("embedding");
                float[] values = new float[vector.size()];
                for (int i = 0; i < values.length; i++) {
                    values[i] = (float) vector.get(i).asDouble();
                }
                out.add(values);
            }
            return new EmbeddingResult(out, tokens);
        } catch (java.io.IOException e) {
            throw new IllegalStateException("embedding 返回无法解析：" + e.getMessage(), e);
        }
    }

    private static String stripSlash(String url) {
        String clean = url.strip();
        return clean.endsWith("/") ? clean.substring(0, clean.length() - 1) : clean;
    }

    private static String quote(String text) {
        try {
            return JSON.writeValueAsString(text);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
