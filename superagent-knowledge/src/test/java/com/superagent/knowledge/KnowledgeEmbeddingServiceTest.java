package com.superagent.knowledge;

import com.superagent.core.apikey.ApiKey;
import com.superagent.core.apikey.ApiKeyStore;
import com.superagent.core.net.EgressDeniedException;
import com.superagent.core.provider.ModelRouter;
import com.superagent.core.security.SecretCipher;
import com.superagent.core.settings.SystemSettingStore;
import com.superagent.platform.apikey.ApiKeyService;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The OpenAI-compatible call on the company's API key pool: the model is chosen here, the endpoint and key come from the pool. */
class KnowledgeEmbeddingServiceTest {

    private static final String DEFAULT_MODEL = "text-embedding-small";

    private HttpServer server;
    private final AtomicReference<String> authorization = new AtomicReference<>();
    private final AtomicReference<String> request = new AtomicReference<>();
    private volatile String response = "{\"data\":[{\"embedding\":[0.1,0.2]}]}";
    private volatile int status = 200;
    private SystemSettingStore settings;
    private List<ApiKey> keyRows;
    private KnowledgeEmbeddingService service;

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/embeddings", exchange -> {
            authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
            request.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] body = response.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        settings = Embeddings.settings();
        SecretCipher cipher = Embeddings.cipher();
        ApiKeyStore store = new ApiKeyStore() {
            @Override public List<ApiKey> list() { return keyRows; }
            @Override public Optional<ApiKey> find(String id) {
                return keyRows.stream().filter(k -> k.id().equals(id)).findFirst();
            }
            @Override public ApiKey save(ApiKey key) { keyRows = List.of(key); return key; }
            @Override public void delete(String id) { keyRows = List.of(); }
        };
        keyRows = List.of(new ApiKey("k1", "pool", "http://127.0.0.1:" + server.getAddress().getPort() + "/v1",
                null, cipher.encrypt("sk-test"), false, true, 1, ApiKey.OK, null, null, Instant.now(), Instant.now()));
        service = new KnowledgeEmbeddingService(settings);
        service.setKeys(new ApiKeyService(store, cipher));
        service.setModels(new ModelRouter() {
            @Override public Optional<ModelChoice> cheapest() { return Optional.empty(); }
            @Override public List<String> chatModels() { return List.of("chat-model", "another-chat-model"); }
            @Override public void reportFailure(String model, String error) { }
            @Override public List<String> embeddingModels() { return List.of(DEFAULT_MODEL, "another-model"); }
        });
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    @Test
    void theDefaultModelAndThePoolsKeyAreUsed() {
        assertThat(service.chosenModel()).isNull();
        assertThat(service.defaultModel()).isEqualTo(DEFAULT_MODEL);
        assertThat(service.availableModels()).containsExactly(DEFAULT_MODEL, "another-model");
        assertThat(service.model()).isEqualTo(DEFAULT_MODEL);
        assertThat(service.config()).get().satisfies(c -> assertThat(c.model()).isEqualTo(DEFAULT_MODEL));

        float[] vector = service.embed("部署步骤");
        assertThat(vector).containsExactly(0.1f, 0.2f);
        assertThat(authorization.get()).isEqualTo("Bearer sk-test");
        assertThat(request.get()).contains("\"model\":\"" + DEFAULT_MODEL + "\"").contains("\"部署步骤\"");
        // Only the chosen model is stored here; the endpoint and key live in the API key pool.
        assertThat(settings.all().get(KnowledgeEmbeddingService.SETTING)).isNull();
    }

    @Test
    void theChosenModelWinsAndBlankGoesBackToTheDefault() {
        service.save("another-model");
        assertThat(service.chosenModel()).isEqualTo("another-model");
        assertThat(service.model()).isEqualTo("another-model");
        assertThat(settings.all().get(KnowledgeEmbeddingService.SETTING)).isEqualTo("another-model");

        service.save("  ");
        assertThat(service.chosenModel()).isNull();
        assertThat(service.model()).isEqualTo(DEFAULT_MODEL);

        // The old JSON configuration is not carried over.
        settings.put(KnowledgeEmbeddingService.SETTING, "{\"url\":\"https://old.example/v1\",\"model\":\"old\",\"dim\":2}");
        assertThat(service.chosenModel()).isNull();
        assertThat(service.model()).isEqualTo(DEFAULT_MODEL);
    }

    @Test
    void anErrorStatusIsAnErrorAndNoKeyMeansNoVectors() {
        status = 401;
        response = "{\"error\":\"bad key\"}";
        assertThatThrownBy(() -> service.embed("x")).hasMessageContaining("401")
                .hasMessageNotContaining("bad key"); // the upstream body is not echoed back

        keyRows = List.of(); // the company has no API key any more
        assertThat(service.enabled()).isFalse();
        assertThat(service.config()).isEmpty();
        assertThatThrownBy(() -> service.embed("x")).hasMessageContaining("API Key");
    }

    @Test
    void aLinkLocalOrNonHttpEndpointIsRefused() {
        keyRows = List.of(new ApiKey("k2", "metadata", "http://169.254.169.254/v1", null,
                Embeddings.cipher().encrypt("sk-test"), false, true, 1, ApiKey.OK, null, null, Instant.now(),
                Instant.now()));
        assertThatThrownBy(() -> service.embed("x")).isInstanceOf(EgressDeniedException.class);

        keyRows = List.of(new ApiKey("k3", "ftp", "ftp://example.com/v1", null,
                Embeddings.cipher().encrypt("sk-test"), false, true, 1, ApiKey.OK, null, null, Instant.now(),
                Instant.now()));
        assertThatThrownBy(() -> service.embed("x")).isInstanceOf(EgressDeniedException.class);
    }

    @Test
    void theCompanysOwnServiceIsUsedInPlaceOfThePool() {
        KnowledgeEmbeddingEndpoint own = new KnowledgeEmbeddingEndpoint(settings, Embeddings.cipher());
        service.setEndpoint(own);
        keyRows = List.of(); // work runs on employees' computers: nothing in the pool
        assertThat(service.enabled()).isFalse();

        String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1/";
        own.save(url, "bge-m3", null); // a self-hosted model: a loopback address, no key
        assertThat(service.config()).get().satisfies(c -> assertThat(c.model()).isEqualTo("bge-m3"));
        assertThat(service.embed("部署步骤")).containsExactly(0.1f, 0.2f);
        assertThat(authorization.get()).isNull();
        assertThat(request.get()).contains("\"model\":\"bge-m3\"");

        own.save(url, "bge-m3", "sk-own");
        service.embed("x");
        assertThat(authorization.get()).isEqualTo("Bearer sk-own");
        assertThat(settings.all().get(KnowledgeEmbeddingEndpoint.SETTING)).doesNotContain("sk-own");
        own.save(url, "bge-m3", " "); // blank keeps the key while the address stays
        service.embed("x");
        assertThat(authorization.get()).isEqualTo("Bearer sk-own");

        // A new address never receives the key saved for the old one.
        own.save("http://localhost:" + server.getAddress().getPort() + "/v1", "bge-m3", null);
        service.embed("x");
        assertThat(authorization.get()).isNull();

        assertThatThrownBy(() -> own.save("http://169.254.169.254/v1", "bge-m3", null))
                .isInstanceOf(EgressDeniedException.class);

        own.save("", "bge-m3", null); // cleared: back to the pool, which has no key
        assertThat(service.enabled()).isFalse();
    }

    @Test
    void manyPassagesGoOutAFewPerRequestAndComeBackInOrder() {
        List<Integer> sizes = new java.util.concurrent.CopyOnWriteArrayList<>();
        java.util.concurrent.atomic.AtomicInteger next = new java.util.concurrent.atomic.AtomicInteger();
        server.createContext("/slow/embeddings", exchange -> {
            int inputs = new com.fasterxml.jackson.databind.ObjectMapper()
                    .readTree(exchange.getRequestBody().readAllBytes()).path("input").size();
            sizes.add(inputs);
            StringBuilder data = new StringBuilder();
            for (int i = 0; i < inputs; i++) {
                data.append(i == 0 ? "" : ",").append("{\"embedding\":[").append(next.getAndIncrement()).append("]}");
            }
            byte[] body = ("{\"data\":[" + data + "],\"usage\":{\"prompt_tokens\":" + inputs + "}}")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        KnowledgeEmbeddingEndpoint own = new KnowledgeEmbeddingEndpoint(settings, Embeddings.cipher());
        service.setEndpoint(own);
        own.save("http://127.0.0.1:" + server.getAddress().getPort() + "/slow", "bge-m3", null);

        int passages = 2 * KnowledgeEmbeddingService.PER_REQUEST + 4; // a backfill batch is several requests
        KnowledgeEmbeddingService.EmbeddingResult result = service.embedAll(
                java.util.stream.IntStream.range(0, passages).mapToObj(i -> "passage " + i).toList());

        assertThat(sizes).containsExactly(KnowledgeEmbeddingService.PER_REQUEST, KnowledgeEmbeddingService.PER_REQUEST, 4);
        assertThat(result.vectors()).hasSize(passages);
        for (int i = 0; i < passages; i++) {
            assertThat(result.vectors().get(i)).containsExactly((float) i);
        }
        assertThat(result.tokens()).isEqualTo(passages);
    }

    @Test
    void aBatchTheEndpointRefusesIsSplitUntilItGoesThrough() throws Exception {
        java.util.List<Integer> sizes = new java.util.concurrent.CopyOnWriteArrayList<>();
        server.createContext("/split/embeddings", exchange -> {
            com.fasterxml.jackson.databind.JsonNode body = new com.fasterxml.jackson.databind.ObjectMapper()
                    .readTree(exchange.getRequestBody().readAllBytes());
            com.fasterxml.jackson.databind.JsonNode input = body.path("input");
            sizes.add(input.size());
            if (input.size() > 2) {
                byte[] err = "{\"error\":\"too large\"}".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(413, err.length);
                exchange.getResponseBody().write(err);
                exchange.close();
                return;
            }
            StringBuilder data = new StringBuilder();
            for (int i = 0; i < input.size(); i++) {
                data.append(i == 0 ? "" : ",").append("{\"embedding\":[").append(input.get(i).asText().replace("p", "")).append("]}");
            }
            byte[] out = ("{\"data\":[" + data + "],\"usage\":{\"prompt_tokens\":" + input.size() + "}}")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, out.length);
            exchange.getResponseBody().write(out);
            exchange.close();
        });
        KnowledgeEmbeddingEndpoint own = new KnowledgeEmbeddingEndpoint(settings, Embeddings.cipher());
        service.setEndpoint(own);
        own.save("http://127.0.0.1:" + server.getAddress().getPort() + "/split", "bge-m3", null);

        KnowledgeEmbeddingService.EmbeddingResult result = service.embedAll(
                java.util.List.of("p1", "p2", "p3", "p4", "p5"));

        assertThat(sizes).containsExactly(5, 2, 3, 1, 2); // first refused, then halves until they fit
        assertThat(result.vectors()).extracting(v -> v[0]).containsExactly(1f, 2f, 3f, 4f, 5f);
        assertThat(result.tokens()).isEqualTo(5);
    }

    @Test
    void theModelThatComesWithTheProgramServesOnlyWhenNothingElseCan() {
        java.util.List<String> asked = new java.util.ArrayList<>();
        KnowledgeBuiltinEmbedding builtin = new KnowledgeBuiltinEmbedding(true, "unused", 1) {
            @Override public synchronized boolean available() { return true; }
            @Override public List<float[]> embed(List<String> texts, boolean asQuery) {
                asked.add((asQuery ? "query:" : "passage:") + texts.get(0));
                return texts.stream().map(t -> new float[]{0.5f, 0.5f}).toList();
            }
        };
        service.setBuiltin(builtin);
        KnowledgeEmbeddingEndpoint own = new KnowledgeEmbeddingEndpoint(settings, Embeddings.cipher());
        service.setEndpoint(own);

        // The pool has a key and a model: it serves, as before.
        assertThat(service.usesBuiltin()).isFalse();
        assertThat(service.embed("x")).containsExactly(0.1f, 0.2f);

        keyRows = List.of(); // one machine, no key, no service: the built-in model, at no cost, told what is a search
        assertThat(service.config()).get().satisfies(c -> assertThat(c.model()).isEqualTo(KnowledgeBuiltinEmbedding.MODEL));
        assertThat(service.embedAll(List.of("部署步骤"))).satisfies(r -> assertThat(r.tokens()).isZero());
        service.embedQuery("怎么部署");
        assertThat(asked).containsExactly("passage:部署步骤", "query:怎么部署");

        // A service of the company's own comes first.
        own.save("http://127.0.0.1:" + server.getAddress().getPort() + "/v1", "bge-m3", null);
        assertThat(service.usesBuiltin()).isFalse();
        assertThat(service.model()).isEqualTo("bge-m3");
        assertThat(service.embed("x")).containsExactly(0.1f, 0.2f);
    }

    @Test
    void severalTextsComeBackInOrder() {
        response = "{\"data\":[{\"embedding\":[1,0]},{\"embedding\":[0,1]}]}";
        assertThat(service.embedAll(List.of("一", "二")).vectors()).containsExactly(new float[]{1, 0}, new float[]{0, 1});
    }
}
