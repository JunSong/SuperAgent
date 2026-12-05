package com.superagent.platform.provider;

import com.superagent.core.chat.RunCredential;
import com.superagent.runtime.cli.CliPaths;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

/** Codex behind a relay: the model list must be the endpoint's, not Codex's built-in OpenAI catalogue. */
class CodexRelayModelListTest {

    @TempDir
    Path dir;

    @Test
    void aCustomEndpointListsItsOwnModelsInsteadOfTheCliCatalogue() throws Exception {
        try (ServerSocket server = new ServerSocket(0, 8, InetAddress.getLoopbackAddress())) {
            Thread http = new Thread(() -> {
                while (!server.isClosed()) {
                    try (Socket s = server.accept()) {
                        BufferedReader in = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8));
                        for (String line; (line = in.readLine()) != null && !line.isEmpty(); ) {
                            // drain the request head; the list is the same whatever was asked
                        }
                        byte[] body = ("{\"data\":[{\"id\":\"gpt-5.5\"},{\"id\":\"deepseek-v4\"}]}")
                                .getBytes(StandardCharsets.UTF_8);
                        OutputStream out = s.getOutputStream();
                        out.write(("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: "
                                + body.length + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.UTF_8));
                        out.write(body);
                        out.flush();
                    } catch (Exception e) {
                        return;
                    }
                }
            });
            http.setDaemon(true);
            http.start();

            ProviderProbe noCli = new ProviderProbe(new CliPaths(dir.toString())) {
                @Override
                public Optional<Path> findBinary(String cli) {
                    return Optional.empty();
                }
            };
            ProviderModelFetcher fetcher = new ProviderModelFetcher(noCli, new MachineCredentials(k -> null, dir, dir));
            String base = "http://127.0.0.1:" + server.getLocalPort() + "/v1";

            var result = fetcher.fetch("codex", new RunCredential("c", base, "sk-test", true));

            assertThat(result.models()).extracting(m -> m.id()).containsExactly("deepseek-v4", "gpt-5.5");
            assertThat(result.source()).isEqualTo("GET " + base + "/models");
        }
    }

    @Test
    void aPlanEndpointListsModelsFromTheSiteRootInsteadOfThePlanPath() throws Exception {
        java.util.List<String> asked = new java.util.ArrayList<>();
        try (ServerSocket server = new ServerSocket(0, 8, InetAddress.getLoopbackAddress())) {
            Thread http = new Thread(() -> {
                while (!server.isClosed()) {
                    try (Socket s = server.accept()) {
                        BufferedReader in = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8));
                        String first = in.readLine();
                        synchronized (asked) { asked.add(first); }
                        for (String line; (line = in.readLine()) != null && !line.isEmpty(); ) {
                            // drain the request head
                        }
                        byte[] body = "{\"data\":[{\"id\":\"glm-5.2\"}]}".getBytes(StandardCharsets.UTF_8);
                        OutputStream out = s.getOutputStream();
                        out.write(("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: "
                                + body.length + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.UTF_8));
                        out.write(body);
                        out.flush();
                    } catch (Exception e) {
                        return;
                    }
                }
            });
            http.setDaemon(true);
            http.start();

            ProviderProbe noCli = new ProviderProbe(new CliPaths(dir.toString())) {
                @Override
                public Optional<Path> findBinary(String cli) {
                    return Optional.empty();
                }
            };
            ProviderModelFetcher fetcher = new ProviderModelFetcher(noCli, new MachineCredentials(k -> null, dir, dir));
            String base = "http://127.0.0.1:" + server.getLocalPort() + "/plan/v3";

            var result = fetcher.fetch("codex", new RunCredential("c", base, "sk-test", true));

            assertThat(result.models()).extracting(m -> m.id()).containsExactly("glm-5.2");
            synchronized (asked) {
                assertThat(asked).containsExactly("GET /v1/models HTTP/1.1");
            }
        }
    }
}
