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
import java.time.Instant;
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
    void keyCrudRefreshesTheAvailableModelsRecordWithoutProbing() throws Exception {
        var server = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/models", exchange -> {
            byte[] body = "{\"data\":[{\"id\":\"model-good\"},{\"id\":\"model-bad\"}]}"
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            try (var out = exchange.getResponseBody()) { out.write(body); }
        });
        server.start();
        try {
            ApiKeyService keys = new ApiKeyService(new Store(), new SecretCipher(null, tmp.resolve("async.key").toString()));
            keys.useGuard(new EgressGuard(List.of("127.0.0.1")));
            String base = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
            var saved = keys.create(new ApiKeyDto.Save("key", base, null, "sk-test", false, true));
            awaitModels(keys, saved.id());
            // Just the list its endpoint returned: no per-model inference call is made.
            assertThat(keys.discover()).extracting(ApiKeyDto.Discovered::id).containsExactlyInAnyOrder("model-good", "model-bad");
            assertThat(keys.modelCounts().get(saved.id())).isEqualTo(2);
            assertThat(keys.poolCredential("codex", "model-good")).isPresent();
            assertThat(keys.poolCredential("codex", "gpt-6.1-terra")).isEmpty();
            assertThat(keys.models(saved.id())).allSatisfy(m -> {
                assertThat(m.status()).isEqualTo("ok");
                assertThat(m.keyName()).isEqualTo("key");
            });
            keys.setEnabled(saved.id(), false);
            assertThat(keys.discover()).isEmpty();
            assertThat(keys.poolCredential("codex", "model-good")).isEmpty();
            keys.setEnabled(saved.id(), true);
            awaitModels(keys, saved.id());
            assertThat(keys.discover()).extracting(ApiKeyDto.Discovered::id).containsExactlyInAnyOrder("model-good", "model-bad");
            keys.delete(saved.id());
            assertThat(keys.discover()).isEmpty();
        } finally { server.stop(0); }
    }

    @Test
    void theAvailableModelsAreTheUnionOfEnabledKeys() throws Exception {
        var server = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/one/models", exchange -> {
            byte[] body = "{\"data\":[{\"id\":\"shared\"},{\"id\":\"from-one\"}]}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            try (var out = exchange.getResponseBody()) { out.write(body); }
        });
        server.createContext("/two/models", exchange -> {
            byte[] body = "{\"data\":[{\"id\":\"shared\"},{\"id\":\"from-two\"}]}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            try (var out = exchange.getResponseBody()) { out.write(body); }
        });
        server.start();
        try {
            ApiKeyService keys = new ApiKeyService(new Store(), new SecretCipher(null, tmp.resolve("union.key").toString()));
            keys.useGuard(new EgressGuard(List.of("127.0.0.1")));
            int port = server.getAddress().getPort();
            var one = keys.create(new ApiKeyDto.Save("one", "http://127.0.0.1:" + port + "/one", null, "sk-1", false, true));
            var two = keys.create(new ApiKeyDto.Save("two", "http://127.0.0.1:" + port + "/two", null, "sk-2", false, true));
            awaitModels(keys, one.id());
            assertThat(keys.discover()).extracting(ApiKeyDto.Discovered::id)
                    .contains("shared", "from-one", "from-two");
            // shared is listed by both keys; each own model by one key.
            assertThat(keys.discover().stream().filter(m -> m.id().equals("shared")).count()).isEqualTo(2);

            // Removing one key drops only the model no other key lists.
            keys.delete(two.id());
            assertThat(keys.discover()).extracting(ApiKeyDto.Discovered::id)
                    .contains("shared", "from-one").doesNotContain("from-two");
        } finally { server.stop(0); }
    }

    @Test
    void aModelRunPicksTheKeyThatListsTheModelNotJustTheFirstPoolEntry() throws Exception {
        var first = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        first.createContext("/ds/v1/models", exchange -> {
            byte[] body = "{\"data\":[{\"id\":\"deepseek-flash\"},{\"id\":\"deepseek-v4-pro\"}]}"
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            try (var out = exchange.getResponseBody()) { out.write(body); }
        });
        first.start();
        var second = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        second.createContext("/ap/v1/models", exchange -> {
            byte[] body = "{\"data\":[{\"id\":\"Qwen3.5-Plus\"},{\"id\":\"DeepSeek-V4-Pro\"}]}"
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            try (var out = exchange.getResponseBody()) { out.write(body); }
        });
        second.start();
        try {
            ApiKeyService keys = new ApiKeyService(new Store(), new SecretCipher(null, tmp.resolve("model-routing.key").toString()));
            keys.useGuard(new EgressGuard(List.of("127.0.0.1")));
            var deepseekKey = keys.create(new ApiKeyDto.Save("deepseek", "http://127.0.0.1:" + first.getAddress().getPort() + "/ds/v1",
                    null, "sk-ds", false, true));
            var aipingKey = keys.create(new ApiKeyDto.Save("aiping.cn", "http://127.0.0.1:" + second.getAddress().getPort() + "/ap/v1",
                    null, "sk-ap", false, true));
            awaitModels(keys, deepseekKey.id());
            awaitModels(keys, aipingKey.id());

            // Without a model the pool keeps its order: the DeepSeek key comes first.
            assertThat(keys.poolCredential("qwen").orElseThrow().credential().apiKey()).isEqualTo("sk-ds");
            // A Qwen model pins the aiping.cn key, which is the one whose list has it (case-insensitively too).
            assertThat(keys.poolCredential("qwen", "Qwen3.5-Plus").orElseThrow().credential().apiKey()).isEqualTo("sk-ap");
            assertThat(keys.poolCredential("qwen", "qwen3.5-plus").orElseThrow().credential().apiKey()).isEqualTo("sk-ap");
            // A DeepSeek model stays on the DeepSeek key even when another key also lists it.
            assertThat(keys.poolCredential("qwen", "deepseek-flash").orElseThrow().credential().apiKey()).isEqualTo("sk-ds");
            // A model no key lists has no model-specific match; the caller falls back to the pool order itself.
            assertThat(keys.poolCredential("qwen", "no-such-model")).isEmpty();
        } finally {
            first.stop(0);
            second.stop(0);
        }
    }

    private static void awaitModels(ApiKeyService keys, String id) throws InterruptedException {
        for (int i = 0; i < 300 && keys.modelsChecking(id); i++) Thread.sleep(10);
        // The background pass may not have started yet right after the call: wait until the record answers.
        for (int i = 0; i < 50 && keys.models(id).isEmpty(); i++) Thread.sleep(10);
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
        // MiniMax Code is Anthropic-compatible: a generic key with an Anthropic address serves it.
        var minimax = keys.poolCredential("minimax").orElseThrow();
        assertThat(minimax.credential().apiKey()).isEqualTo("sk-a");
        assertThat(minimax.credential().baseUrl()).isEqualTo("https://relay.example/anthropic");
        assertThat(minimax.protocol()).isEqualTo("minimax");
    }

    @Test
    void aMiniMaxOpenAiUrlServesMiniMaxCodeOnTheMatchingAnthropicRoot() {
        assertThat(ApiKeyService.minimaxAnthropicFromOpenAi("https://api.minimax.cn/v1"))
                .isEqualTo("https://api.minimax.cn/anthropic");
        assertThat(ApiKeyService.minimaxAnthropicFromOpenAi("https://api.minimax.io/v1"))
                .isEqualTo("https://api.minimax.io/anthropic");
        assertThat(ApiKeyService.minimaxAnthropicFromOpenAi("https://relay.example/v1")).isNull();

        Store store = new Store();
        SecretCipher cipher = new SecretCipher(null, tmp.resolve("mm.key").toString());
        ApiKeyService keys = new ApiKeyService(store, cipher);
        Instant now = Instant.now();
        store.save(new ApiKey("mm", "MiniMax", "https://api.minimax.cn/v1", null, cipher.encrypt("sk-mm"),
                false, true, 1, ApiKey.OK, null, now, now, now));
        store.save(new ApiKey("oa", "OpenAI only", "https://relay.example/v1", null, cipher.encrypt("sk-oa"),
                false, true, 2, ApiKey.OK, null, now, now, now));

        var served = keys.poolCredential("minimax").orElseThrow();
        assertThat(served.keyId()).isEqualTo("mm");
        assertThat(served.credential().apiKey()).isEqualTo("sk-mm");
        assertThat(served.credential().baseUrl()).isEqualTo("https://api.minimax.cn/anthropic");
        assertThat(keys.poolCredential("claude")).isEmpty(); // no Anthropic address was filled in
    }

    @Test
    void miniMaxModelsListedOnTheOpenAiEndpointAreServedToMiniMaxCode() throws Exception {
        var server = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/models", exchange -> {
            byte[] body = "{\"data\":[{\"id\":\"MiniMax-M2.1\"}]}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            try (var out = exchange.getResponseBody()) { out.write(body); }
        });
        server.start();
        try {
            ApiKeyService keys = new ApiKeyService(new Store(),
                    new SecretCipher(null, tmp.resolve("mm-models.key").toString()));
            keys.useGuard(new EgressGuard(List.of("127.0.0.1")));
            String root = "http://127.0.0.1:" + server.getAddress().getPort();
            var saved = keys.create(new ApiKeyDto.Save("local", root + "/v1", root + "/anthropic",
                    "sk-local", false, true));
            awaitModels(keys, saved.id());
            assertThat(keys.poolCredential("minimax", "MiniMax-M2.1")).isPresent();
            assertThat(keys.poolCredential("minimax", "minimax-m2.1")).isPresent();
            assertThat(keys.poolCredential("minimax", "MiniMax-M4")).isEmpty();
        } finally {
            server.stop(0);
        }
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
            awaitModels(keys, good.id());
            // The good key's model is recorded; the failing key lists nothing.
            assertThat(keys.discover()).extracting(ApiKeyDto.Discovered::id).containsExactly("glm-5.2");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void aCodeBuddyKeyIsKeptSeparateAndServedOnlyToCodeBuddy() throws Exception {
        ApiKeyService keys = new ApiKeyService(new Store(),
                new SecretCipher(null, tmp.resolve("cb.key").toString()));
        keys.create(new ApiKeyDto.Save("generic", "https://relay.example/v1", "https://relay.example/anthropic",
                "sk-generic", false, true));
        var cb = keys.create(new ApiKeyDto.Save("CodeBuddy", null, null, "sk-codebuddy", false, true,
                "codebuddy", "https://cb.example/v1"));

        assertThat(cb.cliTarget()).isEqualTo("codebuddy");
        assertThat(cb.codebuddyBaseUrl()).isEqualTo("https://cb.example/v1");
        assertThat(cb.openaiBaseUrl()).isNull();

        // CodeBuddy gets its own key and base URL; generic CLIs never see it.
        var served = keys.poolCredential("codebuddy").orElseThrow();
        assertThat(served.credential().apiKey()).isEqualTo("sk-codebuddy");
        assertThat(served.credential().baseUrl()).isEqualTo("https://cb.example/v1");
        assertThat(served.credential().id()).isEqualTo("pool:" + cb.id());
        assertThat(keys.poolCredential("claude").orElseThrow().credential().apiKey()).isEqualTo("sk-generic");
        assertThat(keys.poolCredential("kimi").orElseThrow().credential().apiKey()).isEqualTo("sk-generic");
        assertThat(keys.poolCredential("gemini")).isEmpty();

        // Test and check don't need an HTTP /models endpoint for CodeBuddy.
        assertThat(keys.test(new ApiKeyDto.Save("x", null, null, "sk-new", false, true,
                "codebuddy", "https://cb.example")).ok()).isTrue();
        assertThat(keys.checkNow(cb.id()).status()).isEqualTo("ok");
        assertThat(keys.hasHealthyPoolCredential("codebuddy")).isTrue();

        // The key's models are its built-in catalogue (recorded, no /models call), so the key page and the Models
        // page can pick them and name this key as their source.
        for (int i = 0; i < 500 && keys.models(cb.id()).isEmpty(); i++) Thread.sleep(10);
        assertThat(keys.models(cb.id())).extracting(ApiKeyDto.Discovered::id)
                .contains("auto", "glm-5.2", "deepseek-v4-flash", "deepseek-v4-pro");
        assertThat(keys.models(cb.id())).allSatisfy(m -> {
            assertThat(m.cli()).isEqualTo("codebuddy");
            assertThat(m.status()).isEqualTo("ok");
            assertThat(m.keyName()).isEqualTo("CodeBuddy");
        });
        assertThat(keys.discover()).extracting(ApiKeyDto.Discovered::id)
                .contains("glm-5.2", "deepseek-v4-flash");
        assertThat(keys.modelCounts().get(cb.id()))
                .isEqualTo((long) com.superagent.platform.provider.ProviderModelFetcher.CODEBUDDY_MODELS.size());
    }

    @Test
    void checkAllRestoresCodeBuddyModelsMissingFromAnOlderKeyRow() throws Exception {
        Store rows = new Store();
        SecretCipher cipher = new SecretCipher(null, tmp.resolve("cb-old.key").toString());
        rows.save(new ApiKey("cb-old", "CodeBuddy", null, null, cipher.encrypt("sk-old"),
                false, true, 1, ApiKey.UNKNOWN, null, null, java.time.Instant.now(), java.time.Instant.now(),
                "codebuddy", null));
        ApiKeyService keys = new ApiKeyService(rows, cipher);

        keys.checkAll(); // the periodic credential sweep

        for (int i = 0; i < 500 && keys.models("cb-old").isEmpty(); i++) Thread.sleep(10);
        assertThat(keys.models("cb-old")).extracting(ApiKeyDto.Discovered::id).contains("auto", "glm-5.2");
        assertThat(rows.find("cb-old").orElseThrow().status()).isEqualTo(ApiKey.OK);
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
