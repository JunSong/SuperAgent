package com.superagent.worker;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.superagent.core.process.LaunchSpec;
import com.superagent.core.process.StagedFile;
import com.superagent.runtime.workspace.LocalWorkspaceFiles;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;

/** v0.4 §3: a run's file MCP on its Worker moves files between its workspace and the control plane, with its token. */
class FilesMcpTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private final HttpClient http = HttpClient.newHttpClient();

    @TempDir
    Path tmp;

    /** What the control plane was asked: method, path and query, token, body. */
    private final List<String> asked = new CopyOnWriteArrayList<>();

    private HttpServer controlPlane() throws Exception {
        HttpServer s = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        s.createContext("/worker-api/runs/", x -> {
            try (x) {
                byte[] body = x.getRequestBody().readAllBytes();
                asked.add(x.getRequestMethod() + " " + x.getRequestURI() + " " + x.getRequestHeaders().getFirst("Authorization")
                        + " " + new String(body, StandardCharsets.UTF_8));
                if (!"Bearer run-token".equals(x.getRequestHeaders().getFirst("Authorization"))) {
                    x.sendResponseHeaders(401, -1);
                    return;
                }
                byte[] out;
                if ("GET".equals(x.getRequestMethod())) {
                    out = "需求文档".getBytes(StandardCharsets.UTF_8);
                    x.getResponseHeaders().set("Content-Disposition", "attachment; filename*=UTF-8''%E9%9C%80%E6%B1%82.md");
                } else {
                    out = "{\"code\":\"ok\",\"data\":\"已交付：封面.png\"}".getBytes(StandardCharsets.UTF_8);
                }
                x.sendResponseHeaders(200, out.length);
                x.getResponseBody().write(out);
            }
        });
        s.start();
        return s;
    }

    private JsonNode rpc(String address, String token, String method, Object params) throws Exception {
        String body = JSON.writeValueAsString(Map.of("jsonrpc", "2.0", "id", 1, "method", method, "params", params));
        HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create(address)).header("Authorization", "Bearer " + token)
                .POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
        return r.statusCode() == 200 ? JSON.readTree(r.body()) : JSON.createObjectNode().put("status", r.statusCode());
    }

    private static String text(JsonNode reply) {
        return reply.path("result").path("content").path(0).path("text").asText();
    }

    @Test
    void aRunPullsAndPushesThroughItsOwnAddressOnly() throws Exception {
        HttpServer cp = controlPlane();
        Path workdir = Files.createDirectories(tmp.resolve("ws"));
        Files.writeString(Files.createDirectories(workdir.resolve("out")).resolve("封面.png"), "PNG");
        Files.writeString(tmp.resolve("secret.txt"), "not the run's");
        WorkerHttp control = new WorkerHttp(URI.create("ws://127.0.0.1:" + cp.getAddress().getPort() + "/c"),
                WorkerCredential.of("lwk_worker"));
        try (FilesMcp mcp = new FilesMcp(control, new LocalWorkspaceFiles())) {
            String address = mcp.open("run-1", workdir);
            assertThat(rpc(address, "run-token", "initialize", Map.of()).path("result").path("capabilities").has("tools")).isTrue();
            List<String> tools = new java.util.ArrayList<>();
            rpc(address, "run-token", "tools/list", Map.of()).path("result").path("tools").forEach(t -> tools.add(t.path("name").asText()));
            assertThat(tools).containsExactly("file_pull", "file_push");

            JsonNode pulled = rpc(address, "run-token", "tools/call", Map.of("name", "file_pull", "arguments", Map.of("file_id", "f1")));
            assertThat(text(pulled)).contains("uploads/需求.md");
            assertThat(Files.readString(workdir.resolve("uploads/需求.md"))).isEqualTo("需求文档");

            JsonNode pushed = rpc(address, "run-token", "tools/call", Map.of("name", "file_push",
                    "arguments", Map.of("file", "out/封面.png", "tags", "封面,课程")));
            assertThat(text(pushed)).isEqualTo("已交付：封面.png");
            assertThat(asked).anySatisfy(a -> assertThat(a)
                    .startsWith("POST /worker-api/runs/run-1/files?name=%E5%B0%81%E9%9D%A2.png&tags=")
                    .endsWith("Bearer run-token PNG"));
            assertThat(asked).as("the Worker's own credential never goes with a run's file").noneMatch(a -> a.contains("lwk_worker"));

            JsonNode outside = rpc(address, "run-token", "tools/call", Map.of("name", "file_push", "arguments", Map.of("file", "../secret.txt")));
            assertThat(outside.path("result").path("isError").asBoolean()).as("nothing outside its workspace").isTrue();
            JsonNode refused = rpc(address, "stolen", "tools/call", Map.of("name", "file_pull", "arguments", Map.of("file_id", "f1")));
            assertThat(refused.path("result").path("isError").asBoolean()).as("the control plane decides by the token").isTrue();

            assertThat(rpc(address.substring(0, address.lastIndexOf('/') + 1) + "guess", "run-token", "tools/list", Map.of())
                    .path("status").asInt()).as("another run's address can't be guessed").isEqualTo(404);
            mcp.close(address);
            assertThat(rpc(address, "run-token", "tools/list", Map.of()).path("status").asInt()).as("the run ended").isEqualTo(404);
        } finally {
            cp.stop(0);
        }
    }

    @Test
    void theWorkerPutsItsAddressWhereARunSaysFilesMcp() {
        LaunchSpec spec = LaunchSpec.of(List.of("codex", "-c", "mcp_servers.superagent_files.url=\"${files-mcp}\""), null)
                .env(Map.of("FILES", "${files-mcp}"))
                .stage(StagedFile.text("${run}/mcp.json", "{\"url\":\"${files-mcp}\"}"));
        assertThat(WorkerSession.usesFilesMcp(spec)).isTrue();
        LaunchSpec real = WorkerSession.withFilesMcp(spec, "http://127.0.0.1:1234/mcp/k");
        assertThat(real.argv().get(2)).isEqualTo("mcp_servers.superagent_files.url=\"http://127.0.0.1:1234/mcp/k\"");
        assertThat(real.env()).containsEntry("FILES", "http://127.0.0.1:1234/mcp/k");
        assertThat(new String(real.files().get(0).content(), StandardCharsets.UTF_8)).isEqualTo("{\"url\":\"http://127.0.0.1:1234/mcp/k\"}");
        assertThat(WorkerSession.usesFilesMcp(LaunchSpec.of(List.of("true"), null))).isFalse();
    }

    /** 1.13: a CLI told its MCP servers on its stdin (Grok, over ACP) gets the address there too. */
    @Test
    void itsStdinGetsTheAddressToo() {
        byte[] line = "{\"url\":\"${files-mcp}\",\"again\":\"${files-mcp}\"}\n".getBytes(StandardCharsets.UTF_8);
        byte[] filled = RunningProcess.replaced(line, "${files-mcp}".getBytes(StandardCharsets.UTF_8),
                "http://127.0.0.1:1234/mcp/k".getBytes(StandardCharsets.UTF_8));
        assertThat(new String(filled, StandardCharsets.UTF_8))
                .isEqualTo("{\"url\":\"http://127.0.0.1:1234/mcp/k\",\"again\":\"http://127.0.0.1:1234/mcp/k\"}\n");
    }

    /**
     * A large file goes in parts; a part whose answer is lost (the control plane restarting, say) is taken up again
     * from where the control plane has it, so no byte goes twice.
     */
    @Test
    void aLargeFileGoesInPartsAndCarriesOnAfterABreak() throws Exception {
        java.io.ByteArrayOutputStream got = new java.io.ByteArrayOutputStream();
        java.util.concurrent.atomic.AtomicInteger puts = new java.util.concurrent.atomic.AtomicInteger();
        HttpServer cp = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        cp.createContext("/worker-api/runs/", x -> {
            try (x) {
                String path = x.getRequestURI().getPath();
                String query = x.getRequestURI().getRawQuery();
                byte[] body = x.getRequestBody().readAllBytes();
                asked.add(x.getRequestMethod() + " " + path + (query == null ? "" : "?" + query));
                String out;
                synchronized (got) {
                    if ("PUT".equals(x.getRequestMethod())) {
                        long offset = Long.parseLong(query.replace("offset=", ""));
                        if (offset != got.size()) {
                            x.sendResponseHeaders(409, -1);
                            return;
                        }
                        got.write(body);
                        if (puts.incrementAndGet() == 2) { // kept, but its answer never arrives
                            x.sendResponseHeaders(503, -1);
                            return;
                        }
                    }
                    out = path.endsWith("/finish") ? "{\"data\":\"已交付：录像.mp4\"}"
                            : "{\"data\":{\"id\":\"up1\",\"size\":10,\"received\":" + got.size() + "}}";
                }
                byte[] b = out.getBytes(StandardCharsets.UTF_8);
                x.sendResponseHeaders(200, b.length);
                x.getResponseBody().write(b);
            }
        });
        cp.start();
        Path workdir = Files.createDirectories(tmp.resolve("ws-big"));
        Files.writeString(workdir.resolve("录像.mp4"), "0123456789");
        WorkerHttp control = new WorkerHttp(URI.create("ws://127.0.0.1:" + cp.getAddress().getPort() + "/c"),
                WorkerCredential.of("lwk_worker"));
        try (FilesMcp mcp = new FilesMcp(control, new LocalWorkspaceFiles())) {
            mcp.parts(4, java.time.Duration.ZERO);
            String address = mcp.open("run-2", workdir);
            JsonNode pushed = rpc(address, "run-token", "tools/call", Map.of("name", "file_push",
                    "arguments", Map.of("file", "录像.mp4")));
            assertThat(text(pushed)).isEqualTo("已交付：录像.mp4");
            assertThat(got.toString(StandardCharsets.UTF_8)).isEqualTo("0123456789");
            assertThat(asked).contains("POST /worker-api/runs/run-2/files/uploads?size=10",
                    "PUT /worker-api/runs/run-2/files/uploads/up1?offset=0",
                    "PUT /worker-api/runs/run-2/files/uploads/up1?offset=4",
                    "GET /worker-api/runs/run-2/files/uploads/up1",
                    "PUT /worker-api/runs/run-2/files/uploads/up1?offset=8");
            assertThat(asked).as("asked where it was rather than sending that part again")
                    .filteredOn(a -> a.endsWith("offset=4")).hasSize(1);
            assertThat(asked.get(asked.size() - 1)).startsWith("POST /worker-api/runs/run-2/files/uploads/up1/finish?name=");
        } finally {
            cp.stop(0);
        }
    }
}
