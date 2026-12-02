package com.superagent.platform.provider;

import com.superagent.core.chat.RunCredential;
import com.superagent.runtime.cli.CliPaths;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** PR #20 review regressions: version≠key-OK, explicit CLI errors must fail the probe. */
class Pr20ProbeRegressionTest {

    @TempDir
    Path dir;

    ProviderInferenceProbe fake(String text) throws Exception {
        Path script = dir.resolve("fake-cli");
        Files.writeString(script, "#!/bin/sh\n"
                + "if [ \"$1\" = \"--version\" ]; then echo 1.0.0; exit 0; fi\n"
                + "printf '%s\\n' '" + text + "'\n");
        script.toFile().setExecutable(true);
        return new ProviderInferenceProbe(new ProviderProbe(new CliPaths(dir.toString())) {
            @Override
            public Optional<Path> findBinary(String c) {
                return Optional.of(script);
            }
        });
    }

    @Test
    void versionAloneMustNotValidateBadKey() throws Exception {
        var probe = fake("{}");
        assertThatThrownBy(() -> probe.checkKey("codebuddy", null, new RunCredential("c", null, "invalid", false)))
                .isInstanceOf(IOException.class);
        assertThatThrownBy(() -> probe.checkKey("gemini", null, new RunCredential("c", null, "invalid", false)))
                .isInstanceOf(IOException.class);
        assertThatThrownBy(() -> probe.checkKey("minimax", null, new RunCredential("c", null, "invalid", false)))
                .isInstanceOf(IOException.class);
    }

    @Test
    void codebuddyExplicitErrorMustFailProbe() throws Exception {
        var probe = fake("{\"type\":\"result\",\"is_error\":true,\"result\":\"Unauthorized: invalid key\"}");
        assertThatThrownBy(() -> probe.check("codebuddy", "auto", new RunCredential("c", null, "invalid", false)))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("Unauthorized");
    }

    @Test
    void codebuddySuccessStillPasses() throws Exception {
        var probe = fake("{\"type\":\"result\",\"is_error\":false,\"result\":\"ok\",\"usage\":{\"input_tokens\":1,\"output_tokens\":1}}");
        assertThatCode(() -> probe.check("codebuddy", "auto", new RunCredential("c", null, "sk", false)))
                .doesNotThrowAnyException();
    }

    /** A Gemini endpoint on a free port answering every call with {@code status} and {@code body}. */
    private static com.sun.net.httpserver.HttpServer gemini(int status, String body, java.util.List<String> seen) throws IOException {
        var server = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", ex -> {
            seen.add(ex.getRequestURI().getPath() + " " + ex.getRequestHeaders().getFirst("x-goog-api-key"));
            byte[] out = body.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            ex.sendResponseHeaders(status, out.length);
            ex.getResponseBody().write(out);
            ex.close();
        });
        server.start();
        return server;
    }

    @Test
    void geminiIsCheckedOverItsApiNotTheCli() throws Exception {
        var probe = fake("this CLI must not be run");
        java.util.List<String> seen = new java.util.concurrent.CopyOnWriteArrayList<>();
        var bad = gemini(400, "{\"error\":{\"code\":400,\"message\":\"API key not valid\"}}", seen);
        try {
            String base = "http://127.0.0.1:" + bad.getAddress().getPort();
            assertThatThrownBy(() -> probe.check("gemini", "gemini-2.5-flash", new RunCredential("c", base, "bad", false)))
                    .isInstanceOf(IOException.class)
                    .hasMessageContaining("API key not valid");
        } finally {
            bad.stop(0);
        }
        var ok = gemini(200, "{\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"ok\"}]}}],"
                + "\"usageMetadata\":{\"promptTokenCount\":5,\"candidatesTokenCount\":1}}", seen);
        try {
            String base = "http://127.0.0.1:" + ok.getAddress().getPort();
            assertThatCode(() -> probe.check("gemini", "gemini-2.5-flash", new RunCredential("c", base, "sk", false)))
                    .doesNotThrowAnyException();
        } finally {
            ok.stop(0);
        }
        org.assertj.core.api.Assertions.assertThat(seen)
                .containsExactly("/v1beta/models/gemini-2.5-flash:generateContent bad",
                        "/v1beta/models/gemini-2.5-flash:generateContent sk");
    }
}
