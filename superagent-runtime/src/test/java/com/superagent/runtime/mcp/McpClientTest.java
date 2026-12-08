package com.superagent.runtime.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.superagent.core.connector.ConnectorTransport;
import com.superagent.core.connector.McpServerSpec;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.OutputStream;
import java.lang.reflect.InvocationTargetException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Reads a server's tool list the standard way, over a local command and over streamable HTTP. */
class McpClientTest {

    /**
     * Scripts run through sh rather than executed themselves: a test that writes a script and execs it at once fails
     * now and then with "Text file busy" (ETXTBSY), when a process another test forks at that moment inherits the
     * script's still-open write handle. sh only reads it.
     */
    private static final String SH = "/bin/sh";

    private final McpClient client = new McpClient();

    @Test
    void stdioImmediatelyExitedServerReportsExitCode(@TempDir Path dir) throws IOException {
        Path server = dir.resolve("exit.sh");
        Files.writeString(server, "#!/bin/sh\nexit 3\n");
        assertThatThrownBy(() -> client.listTools(new McpServerSpec("x", ConnectorTransport.STDIO, null, Map.of(),
                SH, List.of(server.toString()), Map.of()), Duration.ofSeconds(10))).hasMessageContaining("退出码 3");
    }

    /**
     * Whether the next write fails (Broken pipe) or goes through and the read then ends depends on whether another
     * process started at that moment briefly holds the pipe's read end; either way the exit code is what's reported.
     * The write-failure path, with its cause, is {@link #failedWriteReportsDelayedExitAndOriginalCause}.
     */
    @Test
    void stdioClosedInputThenDelayedExitReportsExitCode(@TempDir Path dir) throws IOException {
        Path server = dir.resolve("closed-input.sh");
        Files.writeString(server, """
                #!/bin/sh
                read line
                exec 0<&-
                echo '{"jsonrpc":"2.0","id":1,"result":{}}'
                sleep 0.3
                exit 3
                """);
        assertThatThrownBy(() -> client.listTools(new McpServerSpec("x", ConnectorTransport.STDIO, null, Map.of(),
                SH, List.of(server.toString()), Map.of()), Duration.ofSeconds(10)))
                .hasMessageContaining("退出码 3");
    }

    @Test
    void failedWriteReportsDelayedExitAndOriginalCause() throws Exception {
        com.superagent.core.process.LaunchedProcess process = com.superagent.runtime.process.Processes.launcher()
                .launch(com.superagent.core.process.LaunchSpec.of(List.of("sh", "-c", "sleep 0.3; exit 3"), null).tracked(false));
        IOException failure = new IOException("Broken pipe");
        try {
            assertThatThrownBy(() -> sendWithFailure(process, failure))
                    .hasMessageContaining("退出码 3").hasCause(failure);
        } finally {
            process.kill();
        }
    }

    @Test
    void failedWriteRethrowsOriginalWhenProcessRemainsAlive() throws Exception {
        com.superagent.core.process.LaunchedProcess process = com.superagent.runtime.process.Processes.launcher()
                .launch(com.superagent.core.process.LaunchSpec.of(List.of("sh", "-c", "exec sleep 10"), null).tracked(false));
        IOException failure = new IOException("Broken pipe");
        try {
            assertThatThrownBy(() -> sendWithFailure(process, failure)).isSameAs(failure);
            assertThat(process.alive()).isTrue();
        } finally {
            process.kill();
        }
    }

    @Test
    void interruptedWaitRestoresInterruptAndRethrowsWriteFailure() throws Exception {
        com.superagent.core.process.LaunchedProcess process = com.superagent.runtime.process.Processes.launcher()
                .launch(com.superagent.core.process.LaunchSpec.of(List.of("sh", "-c", "exec sleep 10"), null).tracked(false));
        IOException failure = new IOException("Broken pipe");
        try {
            Thread.currentThread().interrupt();
            assertThatThrownBy(() -> sendWithFailure(process, failure)).isSameAs(failure);
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
        } finally {
            Thread.interrupted();
            process.kill();
        }
    }

    private void sendWithFailure(com.superagent.core.process.LaunchedProcess process, IOException failure) throws Throwable {
        OutputStream out = new OutputStream() {
            @Override
            public void write(int b) throws IOException {
                throw failure;
            }
        };
        var method = McpClient.class.getDeclaredMethod("sendOrExplainExit", OutputStream.class, JsonNode.class, com.superagent.core.process.LaunchedProcess.class);
        method.setAccessible(true);
        try {
            method.invoke(client, out, new ObjectMapper().createObjectNode(), process);
        } catch (InvocationTargetException e) {
            throw e.getCause();
        }
    }

    @Test
    void stdioServerToolsAcrossPagesWithTheTokenFromEnv(@TempDir Path dir) throws IOException {
        // Answers by line order: initialize, (notification), tools/list page 1, page 2. Logs noise on stdout too.
        Path server = dir.resolve("server.sh");
        Files.writeString(server, """
                #!/bin/sh
                read l; echo 'starting up...'; echo '{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":"2025-06-18","capabilities":{}}}'
                read l
                read l; echo '{"jsonrpc":"2.0","id":2,"result":{"tools":[{"name":"list_repos","annotations":{"readOnlyHint":true}}],"nextCursor":"p2"}}'
                read l; echo "{\\"jsonrpc\\":\\"2.0\\",\\"id\\":3,\\"result\\":{\\"tools\\":[{\\"name\\":\\"whoami_$TOKEN\\"}]}}"
                read l
                """);

        List<JsonNode> tools = client.listTools(new McpServerSpec("x", ConnectorTransport.STDIO, null, Map.of(),
                SH, List.of(server.toString()), Map.of("TOKEN", "ada")), Duration.ofSeconds(10));

        assertThat(tools).extracting(t -> t.path("name").asText()).containsExactly("list_repos", "whoami_ada");
        assertThat(tools.get(0).path("annotations").path("readOnlyHint").asBoolean()).isTrue();

        Path dies = dir.resolve("dies.sh");
        Files.writeString(dies, "#!/bin/sh\nexit 3\n");
        assertThatThrownBy(() -> client.listTools(new McpServerSpec("x", ConnectorTransport.STDIO, null, Map.of(),
                SH, List.of(dies.toString()), Map.of()), Duration.ofSeconds(10))).hasMessageContaining("退出");
    }

    @Test
    void aCompanysStdioServerRunsInAScratchDirectoryOnTheMachineItsRunsGoToAndLeavesNothing(@TempDir Path dir)
            throws Exception {
        Path server = dir.resolve("server.sh");
        Files.writeString(server, """
                #!/bin/sh
                read l; echo '{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":"2025-06-18","capabilities":{}}}'
                read l
                read l; echo "{\\"jsonrpc\\":\\"2.0\\",\\"id\\":2,\\"result\\":{\\"tools\\":[{\\"name\\":\\"$(pwd)\\"}]}}"
                read l
                """);
        Path root = Files.createDirectories(dir.resolve("scratch"));
        java.util.List<String> asked = new java.util.ArrayList<>();
        McpClient placed = new McpClient();
        placed.setMachines(new com.superagent.core.worker.CliMachines() {
            @Override public java.util.Optional<String> forCli(String cli) { return java.util.Optional.of("local"); }
            @Override public java.util.Optional<String> scratchRoot(String cli) {
                asked.add(String.valueOf(cli));
                return java.util.Optional.of(root.toString());
            }
        });

        List<JsonNode> tools = com.superagent.core.tenant.TenantContext.callChecked("acme", () -> placed.listTools(
                new McpServerSpec("x", ConnectorTransport.STDIO, null, Map.of(), SH, List.of(server.toString()), Map.of()),
                Duration.ofSeconds(10)));

        assertThat(tools.get(0).path("name").asText()).startsWith(root.resolve("mcp-").toString());
        assertThat(asked).as("sh isn't a program Workers report: any machine").containsExactly("null");
        try (var left = Files.list(root)) {
            assertThat(left).as("its scratch directory is removed").isEmpty();
        }
    }

    @Test
    void streamableHttpKeepsTheSessionAndReadsSseAnswers() throws IOException {
        ObjectMapper json = new ObjectMapper();
        List<String> seen = new ArrayList<>();
        HttpServer http = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        http.createContext("/mcp", ex -> {
            JsonNode m = json.readTree(ex.getRequestBody());
            String auth = ex.getRequestHeaders().getFirst("Authorization");
            seen.add(m.path("method").asText() + "|" + ex.getRequestHeaders().getFirst("Mcp-Session-Id"));
            if (!"Bearer good".equals(auth)) {
                ex.sendResponseHeaders(401, -1);
                ex.close();
                return;
            }
            if (!m.has("id")) {
                ex.sendResponseHeaders(202, -1);
                ex.close();
                return;
            }
            String body;
            if ("initialize".equals(m.path("method").asText())) {
                ex.getResponseHeaders().add("Mcp-Session-Id", "s1");
                ex.getResponseHeaders().add("Content-Type", "application/json");
                body = "{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{}}";
            } else {
                ex.getResponseHeaders().add("Content-Type", "text/event-stream");
                body = "event: message\ndata: {\"jsonrpc\":\"2.0\",\"id\":" + m.path("id").asInt()
                        + ",\"result\":{\"tools\":[{\"name\":\"create_issue\",\"annotations\":{\"destructiveHint\":false}}]}}\n\n";
            }
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, bytes.length);
            ex.getResponseBody().write(bytes);
            ex.close();
        });
        http.start();
        try {
            String url = "http://127.0.0.1:" + http.getAddress().getPort() + "/mcp";
            List<JsonNode> tools = client.listTools(new McpServerSpec("x", ConnectorTransport.HTTP, url,
                    Map.of("Authorization", "Bearer good"), null, List.of(), Map.of()), Duration.ofSeconds(10));
            assertThat(tools).extracting(t -> t.path("name").asText()).containsExactly("create_issue");
            assertThat(seen).containsExactly("initialize|null", "notifications/initialized|s1", "tools/list|s1");

            assertThatThrownBy(() -> client.listTools(new McpServerSpec("x", ConnectorTransport.HTTP, url,
                    Map.of("Authorization", "Bearer stale"), null, List.of(), Map.of()), Duration.ofSeconds(10)))
                    .hasMessageContaining("重新授权");
        } finally {
            http.stop(0);
        }
    }

    @Test
    void callsHttpAndHandlesResultsAndErrors() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        List<JsonNode> requests = new ArrayList<>();
        server.createContext("/mcp", ex -> {
            JsonNode request = mapper.readTree(ex.getRequestBody());
            requests.add(request);
            if (!request.has("id")) { ex.sendResponseHeaders(202, -1); ex.close(); return; }
            String name = request.path("params").path("name").asText();
            String response = switch (name) {
                case "structured" -> "{\"result\":{\"structuredContent\":{\"value\":1}}}";
                case "json" -> "{\"result\":{\"content\":[{\"type\":\"text\",\"text\":\"[1,2]\"}]}}";
                case "prose" -> "{\"result\":{\"content\":[{\"type\":\"text\",\"text\":\"hello world\"}]}}";
                case "tool-error" -> "{\"result\":{\"isError\":true,\"content\":[{\"type\":\"text\",\"text\":\"bad arguments\"}]}}";
                case "rpc-error" -> "{\"error\":{\"message\":\"unknown tool\"}}";
                default -> "{\"result\":{}}";
            };
            byte[] body = response.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(200, body.length); ex.getResponseBody().write(body); ex.close();
        });
        server.start();
        try {
            var spec = new McpServerSpec("x", ConnectorTransport.HTTP, "http://127.0.0.1:" + server.getAddress().getPort() + "/mcp", Map.of(), null, List.of(), Map.of());
            var args = mapper.readTree("{\"key\":3}");
            assertThat(client.callTool(spec, "structured", args, Duration.ofSeconds(5)).structuredContent().path("value").asInt()).isEqualTo(1);
            assertThat(requests.get(2).path("params").path("arguments")).isEqualTo(args);
            assertThat(requests.subList(0, 3)).extracting(r -> r.path("method").asText()).containsExactly("initialize", "notifications/initialized", "tools/call");
            assertThat(client.callTool(spec, "json", args, Duration.ofSeconds(5)).structuredContent().isArray()).isTrue();
            var prose = client.callTool(spec, "prose", args, Duration.ofSeconds(5));
            assertThat(prose.structured()).isFalse();
            assertThat(prose.text()).isEqualTo("hello world");
            assertThatThrownBy(() -> client.callTool(spec, "tool-error", args, Duration.ofSeconds(5))).isInstanceOf(McpToolException.class).hasMessageContaining("bad arguments");
            assertThatThrownBy(() -> client.callTool(spec, "rpc-error", args, Duration.ofSeconds(5))).isInstanceOf(IOException.class).hasMessageContaining("unknown tool");
            assertThatThrownBy(() -> client.callTool(spec, "x", args, Duration.ZERO)).isInstanceOf(IOException.class);
        } finally { server.stop(0); }
    }

    @Test
    void callsStdio(@TempDir Path dir) throws Exception {
        Path server = dir.resolve("call.sh");
        Files.writeString(server, "read l; echo '{\"id\":1,\"result\":{}}'\nread l\nread l; echo '{\"id\":2,\"result\":{\"structuredContent\":{\"ok\":true}}}'\n");
        var spec = new McpServerSpec("x", ConnectorTransport.STDIO, null, Map.of(), SH, List.of(server.toString()), Map.of());
        assertThat(client.callTool(spec, "x", new ObjectMapper().createObjectNode(), Duration.ofSeconds(5)).structuredContent().path("ok").asBoolean()).isTrue();
    }

    @Test
    void callsLegacySse() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var executor = java.util.concurrent.Executors.newCachedThreadPool();
        server.setExecutor(executor);
        var output = new java.util.concurrent.ArrayBlockingQueue<OutputStream>(1);
        server.createContext("/events", ex -> {
            ex.getResponseHeaders().set("Content-Type", "text/event-stream");
            ex.sendResponseHeaders(200, 0);
            try (OutputStream stream = ex.getResponseBody()) {
                stream.write("event: endpoint\ndata: /messages\n\n".getBytes(StandardCharsets.UTF_8)); stream.flush();
                output.put(stream);
                while (!Thread.currentThread().isInterrupted()) Thread.sleep(1000);
            } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        });
        server.createContext("/messages", ex -> {
            JsonNode request = mapper.readTree(ex.getRequestBody());
            if (request.has("id")) {
                String result = request.path("id").asInt() == 1 ? "{}" : "{\"structuredContent\":{\"ok\":true}}";
                String event = "event: message\ndata: {\"id\":" + request.path("id").asInt() + ",\"result\":" + result + "}\n\n";
                try { OutputStream stream = output.take(); stream.write(event.getBytes(StandardCharsets.UTF_8)); stream.flush(); output.put(stream); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            }
            ex.sendResponseHeaders(202, -1); ex.close();
        });
        server.start();
        try {
            var spec = new McpServerSpec("x", ConnectorTransport.SSE, "http://127.0.0.1:" + server.getAddress().getPort() + "/events", Map.of(), null, List.of(), Map.of());
            assertThat(client.callTool(spec, "x", mapper.createObjectNode(), Duration.ofSeconds(5)).structuredContent().path("ok").asBoolean()).isTrue();
        } finally { server.stop(0); executor.shutdownNow(); }
    }
}
