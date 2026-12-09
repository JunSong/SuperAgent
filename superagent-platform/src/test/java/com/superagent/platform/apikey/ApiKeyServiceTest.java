package com.superagent.platform.apikey;

import com.superagent.api.apikey.ApiKeyDto;
import com.superagent.core.apikey.ApiKey;
import com.superagent.core.apikey.ApiKeyStore;
import com.superagent.core.net.EgressGuard;
import com.superagent.core.security.SecretCipher;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

class ApiKeyServiceTest {

    @org.junit.jupiter.api.BeforeEach void company() { com.superagent.core.tenant.TenantContext.set("test-company"); }
    @org.junit.jupiter.api.AfterEach void clearCompany() { com.superagent.core.tenant.TenantContext.clear(); }

    @TempDir
    Path tmp;

    private static final class Store implements ApiKeyStore {
        final List<ApiKey> rows = new java.util.concurrent.CopyOnWriteArrayList<>();
        @Override public List<ApiKey> list() { return rows; }
        @Override public Optional<ApiKey> find(String id) { return rows.stream().filter(k -> k.id().equals(id)).findFirst(); }
        @Override public ApiKey save(ApiKey k) { rows.removeIf(x -> x.id().equals(k.id())); rows.add(k); return k; }
        @Override public void delete(String id) { rows.removeIf(x -> x.id().equals(id)); }
    }

    @Test
    void checksModelsWithTheSpecificKeyInBackgroundAndRechecksWhenReenabled() throws Exception {
        var server = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/models", exchange -> {
            byte[] body = "{\"data\":[{\"id\":\"model-good\"},{\"id\":\"model-bad\"}]}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            try (var out = exchange.getResponseBody()) { out.write(body); }
        });
        server.createContext("/v1/chat/completions", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            boolean good = body.contains("model-good") && "Bearer sk-test".equals(exchange.getRequestHeaders().getFirst("Authorization"));
            byte[] response = (good ? "{\"choices\":[{\"message\":{\"content\":\"1\"}}]}" : "{}").getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(good ? 200 : 403, response.length);
            try (var out = exchange.getResponseBody()) { out.write(response); }
        });
        server.start();
        try {
            ApiKeyService keys = new ApiKeyService(new Store(), new SecretCipher(null, tmp.resolve("async.key").toString()));
            keys.useGuard(new EgressGuard(List.of("127.0.0.1")));
            String base = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
            var saved = keys.create(new ApiKeyDto.Save("key", base, null, "sk-test", false, true));
            for (int i = 0; i < 200 && keys.modelsChecking(saved.id()); i++) Thread.sleep(10);
            assertThat(keys.modelsChecking(saved.id())).isFalse();
            assertThat(keys.discover()).extracting(ApiKeyDto.Discovered::id).containsExactly("model-good");
            assertThat(keys.modelCounts().get(saved.id())).isEqualTo(1);
            assertThat(keys.poolCredential("codex", "model-good")).isPresent();
            assertThat(keys.poolCredential("codex", "model-bad")).isEmpty();
            assertThat(keys.poolCredential("codex", "gpt-6.1-terra")).isEmpty();
            assertThat(keys.models(saved.id())).anySatisfy(m -> {
                assertThat(m.id()).isEqualTo("model-bad");
                assertThat(m.status()).isEqualTo("error");
                assertThat(m.error()).contains("403");
            });
            keys.setEnabled(saved.id(), false);
            assertThat(keys.discover()).isEmpty();
            assertThat(keys.poolCredential("codex", "model-good")).isEmpty();
            keys.setEnabled(saved.id(), true);
            for (int i = 0; i < 200 && keys.modelsChecking(saved.id()); i++) Thread.sleep(10);
            assertThat(keys.discover()).extracting(ApiKeyDto.Discovered::id).containsExactly("model-good");
            keys.delete(saved.id());
            assertThat(keys.discover()).isEmpty();
        } finally { server.stop(0); }
    }

    @Test
    void thePoolServesEachProtocolAndSwitchesToTheNextKey() {
        ApiKeyService keys = new ApiKeyService(new Store(),
                new SecretCipher(null, tmp.resolve("secret.key").toString()));
        keys.create(new ApiKeyDto.Save("relay", "https://relay.example/v1", "https://relay.example/anthropic",
                "sk-a", true, true));
        keys.create(new ApiKeyDto.Save("second", "https://second.example/v1", null, "sk-b", false, true));

        var openai = keys.poolCredential("kimi").orElseThrow(); // an OpenAI-protocol CLI
        assertThat(openai.credential().apiKey()).isEqualTo("sk-a");
        assertThat(openai.credential().baseUrl()).isEqualTo("https://relay.example/v1");
        assertThat(openai.credential().bearer()).isTrue();

        var anthropic = keys.poolCredential("claude").orElseThrow(); // an Anthropic-protocol CLI
        assertThat(anthropic.credential().baseUrl()).isEqualTo("https://relay.example/anthropic");
        assertThat(anthropic.credential().bearer()).isTrue();

        var next = keys.nextPoolCredential("kimi", openai.keyId()).orElseThrow();
        assertThat(next.credential().apiKey()).isEqualTo("sk-b");

        assertThat(keys.poolCredential("gemini")).isEmpty(); // a protocol the shared pool doesn't speak
    }

    @Test
    void aKeyIsCheckedAgainstItsEndpoint() throws Exception {
        com.sun.net.httpserver.HttpServer server =
                com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/models", exchange -> {
            byte[] body = "{\"data\":[{\"id\":\"glm-5.2\"}]}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (var out = exchange.getResponseBody()) { out.write(body); }
        });
        server.createContext("/bad/models", exchange -> exchange.sendResponseHeaders(401, -1));
        server.start();
        try {
            ApiKeyService keys = new ApiKeyService(new Store(),
                    new SecretCipher(null, tmp.resolve("check.key").toString()));
            keys.useGuard(new EgressGuard(List.of("127.0.0.1")));
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            var good = keys.create(new ApiKeyDto.Save("good", base + "/v1", null, "sk-good", false, true));
            var bad = keys.create(new ApiKeyDto.Save("bad", base + "/bad", null, "sk-bad", false, true));

            assertThat(keys.checkNow(good.id()).status()).isEqualTo("ok");
            var failed = keys.checkNow(bad.id());
            assertThat(failed.status()).isEqualTo("error");
            assertThat(failed.lastError()).contains("401");
            // A healthy Key only proves its catalogue endpoint works; an unverified model must not be selectable yet.
            assertThat(keys.discover()).isEmpty();
        } finally {
            server.stop(0);
        }
    }

    @Test
    void aKeyAddressMayNotCarryCredentials() {
        ApiKeyService keys = new ApiKeyService(new Store(),
                new SecretCipher(null, tmp.resolve("creds.key").toString()));
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> keys.create(
                        new ApiKeyDto.Save("relay", "http://user:pass@relay.example/v1", null, "sk-a", false, true)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("用户名或密码");
    }

    @Test
    void aModelsLastInferenceStatusIsShown() throws Exception {
        com.sun.net.httpserver.HttpServer server =
                com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/models", exchange -> {
            byte[] body = "{\"data\":[{\"id\":\"claude-haiku-4-5\"}]}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (var out = exchange.getResponseBody()) { out.write(body); }
        });
        server.start();
        try {
            ApiKeyService keys = new ApiKeyService(new Store(),
                    new SecretCipher(null, tmp.resolve("status.key").toString()));
            keys.useGuard(new EgressGuard(List.of("127.0.0.1")));
            String base = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
            var saved = keys.create(new ApiKeyDto.Save("relay", base, null, "sk-a", false, true));

            // The detail API is deliberately two-state: before an inference probe can prove this model works,
            // it is failing rather than a third, ambiguous "not checked" state.
            var unchecked = keys.models(saved.id());
            assertThat(unchecked).singleElement().satisfies(m -> {
                assertThat(m.status()).isEqualTo("error");
                assertThat(m.error()).contains("尚未完成");
            });

            // The stored model carries an Instant, which plain Jackson cannot deserialize: reading the status
            // field directly must still work.
            String modelsJson = "[{\"id\":\"claude-haiku-4-5\",\"inferStatus\":\"ok\","
                    + "\"inferCheckedAt\":\"2026-12-05T07:43:54Z\"}]";
            keys.setProviderModels(new com.superagent.core.provider.ModelProviderStore() {
                @Override public List<com.superagent.core.provider.ModelProvider> list() { return List.of(); }
                @Override public Optional<com.superagent.core.provider.ModelProvider> findById(String id) { return Optional.empty(); }
                @Override public Optional<com.superagent.core.provider.ModelProvider> findByKey(String key) {
                    return "claude".equals(key) ? Optional.of(new com.superagent.core.provider.ModelProvider(
                            "p", "claude", true, true, true, "2.1.0", "2.1.0", "ok", null, modelsJson,
                            null, null, null, null)) : Optional.empty();
                }
                @Override public com.superagent.core.provider.ModelProvider save(
                        com.superagent.core.provider.ModelProvider provider) { return provider; }
                @Override public void delete(String id) { }
            });
            // A provider's result does not prove this specific Key can run the model.
            assertThat(keys.models(saved.id())).allMatch(m -> !"ok".equals(m.status()));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void theMachineKeysAreImportedIntoThePool() throws Exception {
        Path claude = Files.createDirectories(tmp.resolve("claude-home"));
        Files.writeString(claude.resolve("settings.json"),
                "{\"env\":{\"ANTHROPIC_API_KEY\":\"sk-machine\","
                        + "\"ANTHROPIC_BASE_URL\":\"https://relay.example/anthropic\"}}");
        ApiKeyService keys = new ApiKeyService(new Store(),
                new SecretCipher(null, tmp.resolve("import.key").toString()));
        keys.setMachine(new com.superagent.platform.provider.MachineCredentials(
                claude.toString(), tmp.resolve("codex-home").toString()));
        com.superagent.core.tenant.TenantContext.set("superagent");
        try {
            var result = keys.importMachine();
            assertThat(result.added()).isGreaterThanOrEqualTo(1);
            assertThat(keys.poolCredential("claude")).isPresent();
        } finally {
            com.superagent.core.tenant.TenantContext.clear();
        }
    }
}
