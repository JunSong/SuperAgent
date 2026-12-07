package com.superagent.worker;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.superagent.core.workspace.WorkspaceFiles;
import com.superagent.core.workspace.WorkspaceRef;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URLEncoder;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.HexFormat;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;

/**
 * This Worker's file MCP (v0.4 §3), on 127.0.0.1 only: {@code file_pull} brings a file the run's user can see into the
 * run's workspace, {@code file_push} delivers one from there into Files. The file goes straight between this machine
 * and the control plane's run file endpoint, never through a conversation. Each run gets an address of its own (an
 * unguessable path) bound to its workspace, so a run reaches no other's; what it may fetch or deliver is decided by the
 * control plane, by the run's token, which the CLI sends here and is passed on.
 */
final class FilesMcp implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(FilesMcp.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String PREFIX = "/mcp/";
    static final String PULLED_DIR = "uploads";

    private record Run(String id, Path workdir) {
    }

    private final HttpServer server;
    private final WorkerHttp control;
    private final WorkspaceFiles files;
    private final Map<String, Run> runs = new ConcurrentHashMap<>();
    private final SecureRandom random = new SecureRandom();

    FilesMcp(WorkerHttp control, WorkspaceFiles files) throws IOException {
        this.control = control;
        this.files = files;
        this.server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext(PREFIX, this::handle);
        server.setExecutor(Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "files-mcp");
            t.setDaemon(true);
            return t;
        }));
        server.start();
    }

    /** The address for run {@code run} working in {@code workdir}, until {@link #close(String)}. */
    String open(String run, Path workdir) {
        byte[] key = new byte[24];
        random.nextBytes(key);
        String k = HexFormat.of().formatHex(key);
        runs.put(k, new Run(run, workdir));
        return "http://127.0.0.1:" + server.getAddress().getPort() + PREFIX + k;
    }

    /** The loopback port it listens on. */
    int port() {
        return server.getAddress().getPort();
    }

    /** The run ended: its address answers no more. */
    void close(String address) {
        int at = address.lastIndexOf('/');
        runs.remove(address.substring(at + 1));
    }

    @Override
    public void close() {
        server.stop(0);
    }

    private void handle(HttpExchange x) throws IOException {
        try (x) {
            Run run = runs.get(x.getRequestURI().getPath().substring(PREFIX.length()));
            if (run == null) {
                x.sendResponseHeaders(404, -1);
                return;
            }
            if (!"POST".equals(x.getRequestMethod())) {
                x.sendResponseHeaders(405, -1); // no server-initiated stream
                return;
            }
            String auth = x.getRequestHeaders().getFirst("Authorization");
            String token = auth != null && auth.startsWith("Bearer ") ? auth.substring(7).strip() : null;
            JsonNode body = JSON.readTree(x.getRequestBody());
            JsonNode id = body.get("id");
            if (id == null || id.isNull()) {
                x.sendResponseHeaders(202, -1); // a notification
                return;
            }
            ObjectNode reply = JSON.createObjectNode().put("jsonrpc", "2.0").set("id", id);
            switch (body.path("method").asText("")) {
                case "initialize" -> reply.set("result", initialize(body.path("params")));
                case "ping" -> reply.set("result", JSON.createObjectNode());
                case "tools/list" -> reply.set("result", JSON.createObjectNode().set("tools", tools()));
                case "tools/call" -> reply.set("result", call(run, token, body.path("params")));
                default -> reply.set("error", JSON.createObjectNode().put("code", -32601).put("message", "no such method"));
            }
            byte[] out = JSON.writeValueAsBytes(reply);
            x.getResponseHeaders().set("Content-Type", "application/json");
            x.sendResponseHeaders(200, out.length);
            x.getResponseBody().write(out);
        }
    }

    private static ObjectNode initialize(JsonNode params) {
        ObjectNode r = JSON.createObjectNode();
        r.put("protocolVersion", params.path("protocolVersion").asText("2025-03-26"));
        r.putObject("capabilities").putObject("tools");
        r.putObject("serverInfo").put("name", "superagent-files").put("version", MachineReport.version());
        return r;
    }

    private static ArrayNode tools() {
        ArrayNode tools = JSON.createArrayNode();
        ObjectNode pull = tools.addObject().put("name", "file_pull").put("description",
                "把 Files 里用户能看到的一个文件下载到你的工作区（uploads/ 下），返回它的路径。适合要处理的文件：PPT、PDF、图片、音视频等；"
                        + "工作区随时会被清空，要用就再取一次。");
        schema(pull, Map.of("file_id", "文件 id（任务说明里给的，或用 file_find 查到的）"), "file_id");
        ObjectNode push = tools.addObject().put("name", "file_push").put("description",
                "把工作区里的一个文件（图片、视频、PPT、PDF 等，二进制和大文件也行）作为工作成果交给用户，进「文件」。"
                        + "工作区随时会被清空：交付的东西必须交回，不要只留在本地。");
        schema(push, Map.of("file", "工作区内的文件路径（相对工作区，如 out/封面.png）",
                "name", "交付时的文件名，默认沿用原文件名",
                "replace_id", "要覆盖的已交付文件 id（改的是之前交过的那份时填）",
                "tags", "1~3 个主题标签，逗号分隔",
                "folder", "放到用户的哪个目录（完整路径），没说就不填"), "file");
        return tools;
    }

    private static void schema(ObjectNode tool, Map<String, String> props, String required) {
        ObjectNode s = tool.putObject("inputSchema").put("type", "object");
        ObjectNode p = s.putObject("properties");
        props.forEach((k, v) -> p.putObject(k).put("type", "string").put("description", v));
        s.putArray("required").add(required);
    }

    private ObjectNode call(Run run, String token, JsonNode params) {
        JsonNode args = params.path("arguments");
        try {
            if (token == null) {
                return result("这次运行没有带令牌，不能存取文件", true);
            }
            return switch (params.path("name").asText("")) {
                case "file_pull" -> result(pull(run, token, text(args, "file_id")), false);
                case "file_push" -> result(push(run, token, args), false);
                default -> result("没有这个工具", true);
            };
        } catch (IllegalArgumentException | IOException e) {
            log.debug("run {}: {}", run.id(), e.getMessage()); // told to the agent, which can try otherwise
            return result(e.getMessage() == null ? e.toString() : e.getMessage(), true);
        }
    }

    private String pull(Run run, String token, String fileId) throws IOException {
        HttpResponse<InputStream> r = control.runGet(base(run) + "/" + enc(fileId), token);
        try (InputStream in = r.body()) {
            if (r.statusCode() != 200) {
                throw new IllegalArgumentException(refusal(r.statusCode(), new String(in.readNBytes(4096), StandardCharsets.UTF_8)));
            }
            String name = r.headers().firstValue("Content-Disposition").map(FilesMcp::fileName).orElse(fileId);
            String path = files.place(WorkspaceRef.of(run.workdir().toString()), PULLED_DIR, name, in);
            return "文件（id: " + fileId + "）已取到工作区：" + path + "（只是副本，改完要交付请用 file_push 或 file_write）。";
        }
    }

    private String push(Run run, String token, JsonNode args) throws IOException {
        String file = text(args, "file");
        WorkspaceRef ws = WorkspaceRef.of(run.workdir().toString());
        if (files.stat(ws, file).filter(e -> !e.directory()).isEmpty()) {
            throw new IllegalArgumentException("工作区里没有这个文件：" + file);
        }
        String name = args.path("name").asText("").isBlank() ? Path.of(file).getFileName().toString() : args.path("name").asText();
        StringBuilder q = new StringBuilder("?name=").append(enc(name));
        for (String k : new String[]{"replace_id", "tags", "folder"}) {
            String v = args.path(k).isArray() ? String.join(",", JSON.convertValue(args.path(k), String[].class)) : args.path(k).asText("");
            if (!v.isBlank()) {
                q.append('&').append(k).append('=').append(enc(v));
            }
        }
        long size = files.stat(ws, file).map(WorkspaceFiles.Entry::size).orElse(0L);
        if (size > partSize) {
            String said = inParts(run, token, ws, file, size, q.toString());
            if (said != null) {
                return said;
            }
        }
        try (InputStream in = files.open(ws, file)) {
            HttpResponse<String> r = control.runPost(base(run) + q, token, in);
            if (r.statusCode() != 200) {
                throw new IllegalArgumentException(refusal(r.statusCode(), r.body()));
            }
            return JSON.readTree(r.body()).path("data").asText();
        }
    }

    /** Bytes per part of a large file's upload. */
    private int partSize = 8 * 1024 * 1024;
    /** Tries in a row that got nowhere before an upload in parts gives up. */
    static final int TRIES = 5;

    /** Tests: small parts and no waiting between tries. */
    void parts(int size, Duration pause) {
        this.partSize = size;
        this.pause = pause;
    }

    private Duration pause = Duration.ofSeconds(2);

    /**
     * v0.4 §3: a large file in parts; a part that didn't get through is sent again from where the control plane has it
     * (a dropped connection, the control plane restarting). Null: the control plane takes no parts (older), so the file
     * goes in one.
     */
    private String inParts(Run run, String token, WorkspaceRef ws, String file, long size, String query) throws IOException {
        HttpResponse<String> started = control.runCall("POST", base(run) + "/uploads?size=" + size, token);
        if (started.statusCode() == 404 || started.statusCode() == 405) {
            return null;
        }
        String upload = state(started).path("id").asText();
        String at = base(run) + "/uploads/" + enc(upload);
        byte[] buf = new byte[partSize];
        long received = 0;
        int failed = 0;
        while (received < size) {
            try (InputStream in = files.open(ws, file)) {
                in.skipNBytes(received);
                while (received < size) {
                    int n = in.readNBytes(buf, 0, (int) Math.min(buf.length, size - received));
                    if (n == 0) {
                        throw new IllegalArgumentException("文件在上传中变短了：" + file);
                    }
                    received = state(control.runPut(at + "?offset=" + received, token, buf, n)).path("received").asLong();
                    failed = 0;
                }
            } catch (IOException e) {
                if (++failed >= TRIES) {
                    throw new IOException("上传 " + file + " 在 " + received + "/" + size + " 字节处中断，重试 " + TRIES + " 次都没成功："
                            + e.getMessage(), e);
                }
                log.info("run {}: upload {} broke at {}/{} bytes ({}); carrying on", run.id(), upload, received, size, e.getMessage());
                sleep(pause.multipliedBy(failed));
                received = where(at, token, received);
            }
        }
        HttpResponse<String> done = control.runCall("POST", at + "/finish" + query, token);
        if (done.statusCode() != 200) {
            throw new IllegalArgumentException(refusal(done.statusCode(), done.body()));
        }
        return JSON.readTree(done.body()).path("data").asText();
    }

    /** Where the control plane has the upload; {@code otherwise} when it can't be asked now. */
    private long where(String at, String token, long otherwise) {
        try {
            return state(control.runCall("GET", at, token)).path("received").asLong();
        } catch (IOException e) {
            return otherwise;
        }
    }

    /** An upload's state from an answer; a refusal (not a broken connection or a server error) ends the upload. */
    private static JsonNode state(HttpResponse<String> r) throws IOException {
        if (r.statusCode() == 200) {
            return JSON.readTree(r.body()).path("data");
        }
        if (r.statusCode() >= 500 || r.statusCode() == 409) {
            throw new Interrupted("the control plane answered " + r.statusCode());
        }
        throw new IllegalArgumentException(refusal(r.statusCode(), r.body()));
    }

    /** A part that didn't get through, but may when sent again. */
    private static final class Interrupted extends IOException {
        Interrupted(String why) {
            super(why);
        }
    }

    private static void sleep(Duration d) throws IOException {
        try {
            Thread.sleep(d);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new java.io.InterruptedIOException("upload interrupted");
        }
    }

    private static String base(Run run) {
        return "/worker-api/runs/" + enc(run.id()) + "/files";
    }

    /** What the control plane said when it refused: its message when it sent one. */
    private static String refusal(int status, String body) {
        try {
            String m = JSON.readTree(body).path("message").asText("");
            if (!m.isBlank()) {
                return m;
            }
        } catch (IOException | RuntimeException e) {
            // not JSON: the status says enough
        }
        return status == 401 ? "这次运行的令牌已失效" : "控制面拒绝了（" + status + "）";
    }

    static String fileName(String disposition) {
        java.util.regex.Matcher star = java.util.regex.Pattern.compile("filename\\*=UTF-8''([^;]+)").matcher(disposition);
        if (star.find()) {
            return java.net.URLDecoder.decode(star.group(1), StandardCharsets.UTF_8);
        }
        java.util.regex.Matcher plain = java.util.regex.Pattern.compile("filename=\"?([^\";]+)\"?").matcher(disposition);
        return plain.find() ? plain.group(1) : "file";
    }

    private static String text(JsonNode args, String key) {
        String v = args.path(key).asText("");
        if (v.isBlank()) {
            throw new IllegalArgumentException("缺少参数：" + key);
        }
        return v;
    }

    private static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private static ObjectNode result(String text, boolean error) {
        ObjectNode r = JSON.createObjectNode();
        r.putArray("content").addObject().put("type", "text").put("text", text);
        r.put("isError", error);
        return r;
    }
}
