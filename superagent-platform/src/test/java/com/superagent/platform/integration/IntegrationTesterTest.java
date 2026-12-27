package com.superagent.platform.integration;

import com.superagent.api.integration.SaveIntegrationRequest;
import org.springframework.context.ApplicationEventPublisher;
import com.superagent.api.integration.IntegrationTestResult;
import com.superagent.core.security.SecretCipher;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** Testing a suite's credentials calls the provider with the entered values (a blank secret means the stored one). */
class IntegrationTesterTest {

    @TempDir
    Path tmp;

    private final Map<String, String> values = new HashMap<>();
    private final Map<String, String> answers = new HashMap<>();
    private HttpServer server;
    private IntegrationService integrations;
    private IntegrationTester tester;

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            byte[] body = answers.getOrDefault(path, "{}").getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        String base = "http://127.0.0.1:" + server.getAddress().getPort();
        ApplicationEventPublisher publisher = event -> { };
        integrations = new IntegrationService(new FakeSettings(values), new SecretCipher("", tmp.resolve("k").toString()),
                publisher, new ChannelModeService(new FakeSettings(values), publisher));
        tester = new IntegrationTester(integrations, base, base, base, base, base);
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    @Test
    void aStoredSecretStandsInWhenTheTestLeavesItBlank() {
        integrations.update("feishu", new SaveIntegrationRequest(false, Map.of("appId", "app-1", "appSecret", "sec")), "");
        answers.put("/open-apis/auth/v3/tenant_access_token/internal", "{\"code\":0,\"tenant_access_token\":\"t\"}");

        IntegrationTestResult r = tester.test("feishu", Map.of("appId", "app-1", "appSecret", ""));

        assertThat(r.ok()).isTrue();
    }

    @Test
    void aProviderRefusalIsReportedWithItsReason() {
        answers.put("/v1.0/oauth2/accessToken", "{\"code\":\"invalidClient\",\"message\":\"bad secret\"}");

        IntegrationTestResult r = tester.test("dingtalk", Map.of("clientId", "k", "clientSecret", "wrong"));

        assertThat(r.ok()).isFalse();
        assertThat(r.error()).contains("bad secret");
    }

    @Test
    void wecomAndSlackAnswerWithTheirOwnShape() {
        answers.put("/cgi-bin/gettoken", "{\"errcode\":0,\"access_token\":\"t\"}");
        answers.put("/auth.test", "{\"ok\":true}");

        assertThat(tester.test("wecom", Map.of("corpId", "c", "secret", "s")).ok()).isTrue();
        assertThat(tester.test("slack", Map.of("botToken", "xoxb-1")).ok()).isTrue();
    }

    @Test
    void missingFieldsAndUnknownIntegrationsAreRefusedWithoutACall() {
        assertThat(tester.test("feishu", Map.of()).ok()).isFalse();
        assertThat(tester.test("github", Map.of()).ok()).isFalse();
    }

    private record FakeSettings(Map<String, String> values) implements com.superagent.core.settings.SystemSettingStore {
        @Override public Map<String, String> all() { return new HashMap<>(values); }
        @Override public void put(String key, String value) { values.put(key, value); }
    }
}
