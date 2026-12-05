package com.superagent.runtime.cli;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.superagent.core.chat.AgentEvent;
import com.superagent.core.chat.AgentEventSink;
import com.superagent.core.chat.AgentEventType;
import com.superagent.core.chat.AgentRunRequest;
import com.superagent.core.chat.Cancellation;
import com.superagent.core.usage.TokenUsage;
import com.superagent.runtime.acp.AcpClient;
import com.superagent.runtime.acp.AcpEventMapper;
import com.superagent.runtime.mcp.McpGrants;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Keeps a conversation's ACP-speaking CLI running between its turns. Starting such a CLI costs seconds on every
 * turn (Node, config, the MCP handshake); a kept one is spoken to over the Agent Client Protocol and answers the
 * next message at once. One per session, closed after it sits idle or when the pool is full, and restarted whenever
 * what it was started with changes (model, key, tools, MCP servers).
 *
 * <p>The MCP token is fixed when the process starts but grants are per turn: during a turn the standing token stands
 * in for that turn's grant ({@link McpGrants#standIn}), and between turns it stands for nothing. A CLI whose ACP
 * reports no usage gets its turn's tokens from {@link Profile#loggedTokens}, which reads what the CLI logged itself.
 *
 * <p>Whatever can't be kept (it fails to start, the CLI doesn't speak ACP, the user stops the turn) falls back to,
 * or leaves the next turn to, the ordinary one-shot run; nothing here changes what a turn does, only how fast it starts.
 */
final class AcpKeptSessions {

    /** What differs from one ACP CLI to another: how it starts, where its home is, and what it reports. */
    interface Profile {
        /** "kimi", "grok" — used in logs and messages. */
        String label();

        /** The home directory's name under {@code .superagent}, which a turn must not read. */
        String homeName();

        List<String> command(AgentRunRequest request);

        Path home(AgentRunRequest request);

        void applyCliPaths(ProcessBuilder pb);

        /** Env and files the CLI needs before it starts (its own config, its key, its endpoint). */
        void prepare(ProcessBuilder pb, AgentRunRequest request, Path home) throws IOException;

        long timeoutSeconds();

        /** Extra {@code _meta} for {@code session/new} / {@code session/load} (rules, approval mode), or null. */
        default ObjectNode sessionMeta(AgentRunRequest request) {
            return null;
        }

        /** The CLI's own session id to load, if it had one. */
        default String savedSession(AgentRunRequest request) {
            return request.isFirstTurn() ? null : request.agentSessionId();
        }

        /** Remembers the session for a runner that prints it (the one-shot fallback); nothing by default. */
        default void rememberSession(AgentRunRequest request, String id) {
        }

        /** A note of where the CLI's own logs stand before the turn. */
        default Map<Path, Long> logsBefore(AgentRunRequest request, Path home) {
            return Map.of();
        }

        /** The tokens the CLI logged during the turn, when its ACP says nothing. */
        default List<TokenUsage> loggedTokens(AgentRunRequest request, Path home, String sessionId, Map<Path, Long> before) {
            return List.of();
        }

        /** What a conversation started fresh carries in its first message. */
        default String systemPrompt(AgentRunRequest request) {
            return request.systemPromptWithMemory();
        }
    }

    private static final Logger log = LoggerFactory.getLogger(AcpKeptSessions.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    /** After this many failed starts the CLI evidently doesn't speak ACP here: stop paying for it every turn. */
    private static final int START_FAILURES = 3;

    private final Profile profile;
    private final McpGrants grants; // null in tests without MCP
    private final Duration idle;
    private final int max;
    /** Idle kept CLIs by session, least recently used first; a CLI is taken out while it runs a turn. */
    private final Map<String, Kept> idleBySession = new LinkedHashMap<>(16, 0.75f, true);
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "acp-kept");
        t.setDaemon(true);
        return t;
    });
    private int startFailures;

    AcpKeptSessions(Profile profile, McpGrants grants, Duration idle, int max) {
        this.profile = profile;
        this.grants = grants;
        this.idle = idle;
        this.max = Math.max(1, max);
        log.info("{} kept sessions on (idle {} min, at most {})", profile.label(), idle.toMinutes(), this.max);
        timer.scheduleWithFixedDelay(this::closeIdle, 30, 30, TimeUnit.SECONDS);
    }

    /**
     * Runs the turn on the session's kept CLI, starting one if needed. False when the ACP path didn't take the turn,
     * so the caller runs it the ordinary way.
     */
    boolean run(AgentRunRequest request, AgentEventSink sink, Cancellation cancellation) {
        if (startFailures >= START_FAILURES || request.credential() == null) {
            return false; // it isn't speaking ACP, or this company has no key: the ordinary run says so
        }
        String fingerprint = fingerprint(request);
        Kept kept;
        synchronized (idleBySession) {
            kept = idleBySession.remove(request.sessionId());
        }
        if (kept != null && (!kept.alive() || !kept.fingerprint.equals(fingerprint))) {
            log.info("session {}: kept {} {} is stale (it exited, or the run changed); starting another",
                    request.sessionId(), profile.label(), kept.pid());
            kept.close();
            kept = null;
        }
        if (kept == null) {
            try {
                kept = start(request, fingerprint);
            } catch (IOException | RuntimeException e) {
                startFailures++;
                log.warn("session {}: could not keep {} running ({}); running the turn the ordinary way",
                        request.sessionId(), profile.label(),
                        e.getClass().getSimpleName() + (e.getMessage() == null ? "" : ": " + e.getMessage()), e);
                return false;
            }
            startFailures = 0;
        } else {
            log.info("session {}: reusing kept {} {}", request.sessionId(), profile.label(), kept.pid());
        }
        boolean done = kept.turn(request, sink, cancellation);
        if (done && kept.alive() && !cancellation.isCancelled()) {
            keep(request.sessionId(), kept);
        } else {
            kept.close();
        }
        return true;
    }

    void closeAll() {
        List<Kept> all;
        synchronized (idleBySession) {
            all = new ArrayList<>(idleBySession.values());
            idleBySession.clear();
        }
        all.forEach(Kept::close);
        timer.shutdownNow();
    }

    int idleCount() {
        synchronized (idleBySession) {
            return idleBySession.size();
        }
    }

    private void keep(String sessionId, Kept kept) {
        kept.lastUsed = Instant.now();
        List<Kept> evicted = new ArrayList<>();
        synchronized (idleBySession) {
            idleBySession.put(sessionId, kept);
            var it = idleBySession.values().iterator();
            while (idleBySession.size() > max && it.hasNext()) {
                evicted.add(it.next()); // least recently used first
                it.remove();
            }
        }
        evicted.forEach(Kept::close);
    }

    private void closeIdle() {
        Instant cutoff = Instant.now().minus(idle);
        List<Kept> expired = new ArrayList<>();
        synchronized (idleBySession) {
            idleBySession.values().removeIf(k -> {
                boolean gone = k.lastUsed.isBefore(cutoff) || !k.alive();
                if (gone) {
                    expired.add(k);
                }
                return gone;
            });
        }
        expired.forEach(Kept::close);
    }

    private Kept start(AgentRunRequest request, String fingerprint) throws IOException {
        Path home = profile.home(request);
        Files.createDirectories(home);
        List<String> cmd = profile.command(request);
        ProcessBuilder pb = new ProcessBuilder(cmd).directory(new File(request.workspaceDir()));
        com.superagent.core.security.ChildEnvironment.limit(pb); // none of the server's secrets for the agent's shell
        profile.applyCliPaths(pb);
        profile.prepare(pb, request, home);
        com.superagent.runtime.sandbox.RunSandbox.current().confine(pb,
                java.nio.file.Path.of(request.workspaceDir()), request.addDirs());
        Process process = CliProcesses.track(pb.start());
        log.info("session {}: started kept {} {} ({}, home={})", request.sessionId(), profile.label(), process.pid(),
                String.join(" ", cmd), home);
        AcpClient client = new AcpClient(process, Duration.ofSeconds(profile.timeoutSeconds()));
        Kept kept = new Kept(process, client, fingerprint, request.sessionId(), home,
                McpGrants.tokenIn(request.mcpConfig()));
        try {
            kept.initialize();
        } catch (RuntimeException e) {
            kept.close();
            String tail = kept.tail();
            throw new IOException(profile.label() + " acp initialize failed: " + e.getMessage()
                    + (tail.isBlank() ? "" : " — " + tail), e);
        }
        return kept;
    }

    /**
     * What the CLI was started with, except what differs from turn to turn by design: the message, the memory a
     * conversation starts from, whether it's resuming, and SuperAgent's own MCP token (it stands in for each turn's).
     */
    String fingerprint(AgentRunRequest request) {
        StringBuilder sb = new StringBuilder();
        sb.append(request.workspaceDir()).append('\n').append(request.model()).append('\n').append(request.effort()).append('\n')
                .append(request.allowedTools()).append('\n').append(request.skipPermissions()).append('\n');
        String token = McpGrants.tokenIn(request.mcpConfig());
        String mcp = request.mcpConfig() == null ? "" : request.mcpConfig();
        sb.append(token == null ? mcp : mcp.replace(token, "")).append('\n');
        var c = request.credential();
        if (c != null) {
            sb.append(c.baseUrl()).append('\n').append(c.bearer()).append('\n').append(c.apiKey());
        }
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(sb.toString().getBytes(StandardCharsets.UTF_8))); // never keep a key around in clear
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** One kept CLI: its process, the ACP conversation in it, and what it was started with. */
    private final class Kept {
        private final Process process;
        private final AcpClient client;
        private final String fingerprint;
        private final String token;
        private final Path home;
        private final String sessionName;
        private final StringBuilder stderrTail = new StringBuilder();
        private String acpSession;
        private boolean fresh = true; // no prior conversation in this process: the first prompt carries the memory
        private volatile Instant lastUsed = Instant.now();

        Kept(Process process, AcpClient client, String fingerprint, String sessionName, Path home, String token) {
            this.process = process;
            this.client = client;
            this.fingerprint = fingerprint;
            this.sessionName = sessionName;
            this.home = home;
            this.token = token;
            Thread stderr = new Thread(this::drain, "acp-kept-stderr-" + sessionName);
            stderr.setDaemon(true);
            stderr.start();
        }

        long pid() {
            return process.pid();
        }

        /** What the CLI last printed on stderr, for the log when it can't be kept. */
        String tail() {
            synchronized (stderrTail) {
                return stderrTail.toString().strip();
            }
        }

        boolean alive() {
            return process.isAlive();
        }

        void close() {
            try {
                client.close();
            } finally {
                CliProcesses.kill(process);
            }
        }

        private void initialize() {
            ObjectNode params = JSON.createObjectNode();
            params.put("protocolVersion", AcpClient.PROTOCOL_VERSION);
            ObjectNode capabilities = params.putObject("clientCapabilities");
            capabilities.putObject("fs").put("readTextFile", true).put("writeTextFile", true);
            capabilities.put("terminal", false);
            params.putObject("clientInfo").put("name", "superagent").put("version", "1.0");
            JsonNode message = client.request("initialize", params).orTimeout(30, TimeUnit.SECONDS).join().json();
            if (message.has("error")) {
                throw new IllegalStateException(profile.label() + " acp initialize: " + rpcError(message));
            }
            client.notify("notifications/initialized", JSON.createObjectNode());
        }

        /** Brings up the conversation: loads the one this chat had, or starts a new one; false when neither worked. */
        private boolean open(AgentRunRequest request, AgentEventSink sink, AtomicLong seq) {
            String saved = profile.savedSession(request);
            String id = saved == null ? null : session(request, "session/load", saved);
            if (id == null && saved != null) {
                log.info("session {}: {} has no ACP session {}; starting a new conversation",
                        request.sessionId(), profile.label(), saved);
            }
            if (id == null) {
                id = session(request, "session/new", null);
                fresh = true;
            } else {
                fresh = false;
            }
            if (id == null) {
                emit(sink, request, seq.getAndIncrement(), AgentEventType.ERROR,
                        profile.label() + " could not start a session");
                return false;
            }
            acpSession = id;
            profile.rememberSession(request, id);
            emit(sink, request, seq.getAndIncrement(), AgentEventType.SYSTEM, id);
            return true;
        }

        /** One {@code session/new} or {@code session/load}; the session id back, or null. */
        private String session(AgentRunRequest request, String method, String sessionId) {
            ObjectNode params = AcpClient.mcpServers(mcpServers(request));
            params.put("cwd", request.workspaceDir());
            if (sessionId != null) {
                params.put("sessionId", sessionId);
            }
            ObjectNode meta = profile.sessionMeta(request);
            if (meta != null && !meta.isEmpty()) {
                params.set("_meta", meta);
            }
            try {
                JsonNode message = client.request(method, params).orTimeout(60, TimeUnit.SECONDS).join().json();
                if (message.has("error") || message.path("result").isMissingNode()) {
                    if (message.has("error")) {
                        log.info("session {}: {} {} failed: {}", request.sessionId(), profile.label(), method,
                                rpcError(message));
                    }
                    return null;
                }
                String id = message.path("result").path("sessionId").asText("");
                return id.isBlank() ? null : id;
            } catch (RuntimeException e) {
                log.info("session {}: {} {} failed: {}", request.sessionId(), profile.label(), method, e.getMessage());
                return null;
            }
        }

        /** The turn: the prompt, the updates it streams, and the permissions and file requests it makes. */
        boolean turn(AgentRunRequest request, AgentEventSink sink, Cancellation cancellation) {
            AtomicLong seq = new AtomicLong();
            boolean opened = acpSession == null;
            if (opened && !open(request, sink, seq)) {
                return false;
            }
            if (!opened) {
                // The turn starts now on a CLI that was already running: its timing must not count the model wait
                // as start-up (the timer closes start-up on the first event).
                emit(sink, request, seq.getAndIncrement(), AgentEventType.SYSTEM, acpSession);
            }
            String standing = token;
            String current = McpGrants.tokenIn(request.mcpConfig());
            if (grants != null && standing != null && current != null) {
                grants.standIn(standing, current);
            }
            cancellation.onCancel(this::close);
            ScheduledFuture<?> deadline = timer.schedule(this::close, profile.timeoutSeconds(), TimeUnit.SECONDS);
            StringBuilder text = new StringBuilder();
            AtomicBoolean usageReported = new AtomicBoolean();
            Map<Path, Long> logsBefore = profile.logsBefore(request, home);
            try {
                String prompt = promptText(request);
                CompletableFuture<AcpClient.Message> answer = client.request("session/prompt",
                        AcpEventMapper.prompt(acpSession, prompt));
                fresh = false;
                long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(profile.timeoutSeconds());
                while (System.nanoTime() < until && !answer.isDone()) {
                    AcpClient.Message message;
                    try {
                        message = client.take(Duration.ofSeconds(1));
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        emit(sink, request, seq.getAndIncrement(), AgentEventType.ERROR,
                                profile.label() + " turn interrupted");
                        return false;
                    }
                    if (message != null) {
                        handle(request, sink, seq, message, text, usageReported);
                    }
                }
                // Drain anything that raced the prompt response.
                try {
                    AcpClient.Message late;
                    while ((late = client.take(Duration.ofMillis(50))) != null) {
                        handle(request, sink, seq, late, text, usageReported);
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                JsonNode message = answer.orTimeout(Math.max(1, (until - System.nanoTime()) / 1_000_000),
                        TimeUnit.MILLISECONDS).join().json();
                if (message.has("error")) {
                    emit(sink, request, seq.getAndIncrement(), AgentEventType.ERROR,
                            profile.label() + " turn failed: " + rpcError(message));
                    return false;
                }
                String stopReason = message.path("result").path("stopReason").asText("");
                if ("cancelled".equals(stopReason)) {
                    emit(sink, request, seq.getAndIncrement(), AgentEventType.ERROR,
                            profile.label() + " stopped the turn: cancelled");
                    return false;
                }
                if (!"end_turn".equals(stopReason) && !stopReason.isBlank()) {
                    emit(sink, request, seq.getAndIncrement(), AgentEventType.ERROR,
                            profile.label() + " stopped the turn: " + stopReason);
                    return false;
                }
                JsonNode meta = message.path("result").path("_meta");
                if (meta.isObject()) {
                    ObjectNode usageParams = JSON.createObjectNode();
                    usageParams.set("usage", meta.path("usage").isObject() ? meta.get("usage") : meta);
                    reportUsage(request, sink, seq, usageParams, usageReported);
                }
                if (!usageReported.get()) {
                    List<TokenUsage> tokens = profile.loggedTokens(request, home, acpSession, logsBefore);
                    if (!tokens.isEmpty() && !tokens.get(0).nothingUsed()) {
                        Tokens.emit(sink, request.sessionId(), seq.getAndIncrement(), tokens);
                    }
                }
                emit(sink, request, seq.getAndIncrement(), AgentEventType.RESULT, text.toString());
                return true;
            } catch (RuntimeException e) {
                if (!cancellation.isCancelled()) {
                    emit(sink, request, seq.getAndIncrement(), AgentEventType.ERROR,
                            profile.label() + " run failed: " + e.getMessage());
                }
                return false;
            } finally {
                deadline.cancel(false);
                cancellation.onCancel(null);
                if (grants != null && standing != null) {
                    grants.release(standing);
                }
            }
        }

        /** The user's message; a conversation started fresh carries the system prompt and memory in its first one. */
        private String promptText(AgentRunRequest request) {
            String system = fresh ? profile.systemPrompt(request) : null;
            return system == null || system.isBlank() ? request.prompt() : system + "\n\n---\n\n" + request.prompt();
        }

        /** Handles one message from the agent: an update, a permission request, or a file request. */
        private void handle(AgentRunRequest request, AgentEventSink sink, AtomicLong seq, AcpClient.Message message,
                            StringBuilder text, AtomicBoolean usageReported) {
            String method = message.method();
            if ("session/update".equals(method)) {
                JsonNode params = message.params();
                for (AcpEventMapper.Mapped mapped : AcpEventMapper.mapUpdate(params)) {
                    if (mapped.type() == AgentEventType.TEXT) {
                        text.append(mapped.payload());
                    }
                    emit(sink, request, seq.getAndIncrement(), mapped.type(), mapped.payload());
                }
                if (AcpEventMapper.isUsageUpdate(params)) {
                    reportUsage(request, sink, seq, params, usageReported);
                }
                return;
            }
            if ("session/request_permission".equals(method)) {
                answerPermission(request, sink, seq, message);
                return;
            }
            if ("fs/read_text_file".equals(method)) {
                answerRead(request, message);
                return;
            }
            if ("fs/write_text_file".equals(method)) {
                answerWrite(request, message);
            }
        }

        private void answerRead(AgentRunRequest request, AcpClient.Message message) {
            if (!fsAllowed(request, false)) {
                client.respondError(message.id(), -32602, "read not permitted by this run's tool allowlist");
                return;
            }
            Path file = resolveInWorkspace(request, message.params().path("path").asText(""), true);
            if (file == null) {
                client.respondError(message.id(), -32602,
                        "path outside workspace: " + message.params().path("path").asText(""));
                return;
            }
            try {
                String content = Files.readString(file);
                Integer line = message.params().path("line").isNumber() ? message.params().path("line").asInt() : null;
                Integer limit = message.params().path("limit").isNumber() ? message.params().path("limit").asInt() : null;
                if (line != null || limit != null) {
                    content = sliceLines(content, line == null ? 1 : line, limit);
                }
                client.respond(message.id(), JSON.createObjectNode().put("content", content));
            } catch (IOException e) {
                client.respondError(message.id(), -32000, "could not read: " + e.getMessage());
            }
        }

        private void answerWrite(AgentRunRequest request, AcpClient.Message message) {
            if (!fsAllowed(request, true)) {
                client.respondError(message.id(), -32602, "write not permitted by this run's tool allowlist");
                return;
            }
            Path file = resolveInWorkspace(request, message.params().path("path").asText(""), false);
            if (file == null) {
                client.respondError(message.id(), -32602,
                        "path outside workspace: " + message.params().path("path").asText(""));
                return;
            }
            try {
                Path parent = file.getParent();
                if (parent != null) {
                    Files.createDirectories(parent);
                }
                Files.writeString(file, message.params().path("content").asText(""));
                client.respond(message.id(), null);
            } catch (IOException e) {
                client.respondError(message.id(), -32000, "could not write: " + e.getMessage());
            }
        }

        private void answerPermission(AgentRunRequest request, AgentEventSink sink, AtomicLong seq,
                                      AcpClient.Message message) {
            AcpEventMapper.PermissionRequest permission = AcpEventMapper.mapPermission(message.params());
            boolean allowed = request.skipPermissions()
                    || AcpEventMapper.allowlistMatches(request.allowedTools(), permission);
            String option = AcpEventMapper.optionFor(permission, allowed);
            ObjectNode result = JSON.createObjectNode();
            result.set("outcome", JSON.createObjectNode()
                    .put("outcome", "selected")
                    .put("optionId", option == null ? AcpClient.PermissionDecision.REJECT_ONCE : option));
            client.respond(message.id(), result);
            if (!allowed) {
                String label = permission.label();
                if (label.isBlank()) {
                    label = AcpEventMapper.permissionTool(permission);
                }
                emit(sink, request, seq.getAndIncrement(), AgentEventType.TOOL_RESULT, "Permission denied: " + label);
            }
        }

        private void drain() {
            try (var reader = new java.io.BufferedReader(
                    new java.io.InputStreamReader(process.getErrorStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    synchronized (stderrTail) {
                        stderrTail.append(line).append('\n');
                        if (stderrTail.length() > 2048) {
                            stderrTail.delete(0, stderrTail.length() - 2048);
                        }
                    }
                }
            } catch (IOException e) {
                // the process went away; whatever was read stands
            }
        }
    }

    private boolean fsAllowed(AgentRunRequest request, boolean write) {
        if (request.skipPermissions()) {
            return true;
        }
        if (write) {
            return permitted(request, "Edit") || permitted(request, "Write");
        }
        return permitted(request, "Read") || permitted(request, "Edit") || permitted(request, "Write");
    }

    private static boolean permitted(AgentRunRequest request, String tool) {
        return AcpEventMapper.allowlistMatches(request.allowedTools(),
                new AcpEventMapper.PermissionRequest("", tool, tool, "", null, List.of()));
    }

    /** Absolute path under the workspace, or null when the agent tried to leave it or touch the CLI's own home. */
    Path resolveInWorkspace(AgentRunRequest request, String path, boolean mustExist) {
        if (path == null || path.isBlank()) {
            return null;
        }
        try {
            Path workspace = Path.of(request.workspaceDir()).toAbsolutePath().normalize();
            if (Files.exists(workspace)) {
                workspace = workspace.toRealPath();
            }
            Path homeRoot = workspace.resolve(".superagent").resolve(profile.homeName()).normalize();
            Path candidate = Path.of(path).isAbsolute()
                    ? Path.of(path).normalize()
                    : workspace.resolve(path).normalize();
            if (mustExist) {
                if (!Files.isRegularFile(candidate)) {
                    return null;
                }
                Path real = candidate.toRealPath();
                if (!real.startsWith(workspace) || real.startsWith(homeRoot)) {
                    return null;
                }
                return real;
            }
            if (candidate.startsWith(homeRoot)) {
                return null;
            }
            if (Files.exists(candidate)) {
                Path real = candidate.toRealPath();
                if (!real.startsWith(workspace) || real.startsWith(homeRoot)) {
                    return null;
                }
                return real;
            }
            // New file: every existing ancestor must stay inside the workspace.
            Path probe = candidate.getParent();
            while (probe != null && !Files.exists(probe)) {
                probe = probe.getParent();
            }
            if (probe == null) {
                return null;
            }
            Path realParent = probe.toRealPath();
            if (!realParent.startsWith(workspace) || realParent.startsWith(homeRoot)) {
                return null;
            }
            if (!candidate.startsWith(workspace)) {
                return null;
            }
            return candidate;
        } catch (IOException e) {
            return null;
        }
    }

    private static String sliceLines(String content, int startLine, Integer limit) {
        String[] lines = content.split("\n", -1);
        int from = Math.max(0, startLine - 1);
        if (from >= lines.length) {
            return "";
        }
        int to = limit == null ? lines.length : Math.min(lines.length, from + Math.max(0, limit));
        return String.join("\n", java.util.Arrays.copyOfRange(lines, from, to));
    }

    private static void reportUsage(AgentRunRequest request, AgentEventSink sink, AtomicLong seq, JsonNode params,
                                    AtomicBoolean once) {
        List<TokenUsage> tokens = AcpEventMapper.mapUsage(params, modelOf(request));
        if (tokens.isEmpty() || !once.compareAndSet(false, true)) {
            return;
        }
        Tokens.emit(sink, request.sessionId(), seq.getAndIncrement(), tokens);
        Double cost = AcpEventMapper.mapCost(params);
        if (cost != null) {
            emit(sink, request, seq.getAndIncrement(), AgentEventType.USAGE, String.valueOf(cost));
        }
    }

    /** The MCP servers of this turn, in the shape ACP expects. */
    private static List<AcpClient.McpServer> mcpServers(AgentRunRequest request) {
        List<AcpClient.McpServer> out = new ArrayList<>();
        if (request.mcpConfig() == null || request.mcpConfig().isBlank()) {
            return out;
        }
        try {
            JsonNode servers = JSON.readTree(request.mcpConfig()).path("mcpServers");
            servers.fields().forEachRemaining(entry -> {
                JsonNode server = entry.getValue();
                String type = server.path("type").asText("");
                String name = entry.getKey();
                if ("http".equals(type) || "sse".equals(type)) {
                    String url = server.path("url").asText("");
                    if (url.isBlank()) {
                        return;
                    }
                    Map<String, String> headers = new LinkedHashMap<>();
                    server.path("headers").fields().forEachRemaining(h -> headers.put(h.getKey(), h.getValue().asText("")));
                    out.add(AcpClient.McpServer.http(name, url, headers));
                } else if ("stdio".equals(type)) {
                    List<String> args = new ArrayList<>();
                    server.path("args").forEach(a -> args.add(a.asText()));
                    Map<String, String> env = new LinkedHashMap<>();
                    server.path("env").fields().forEachRemaining(e -> env.put(e.getKey(), e.getValue().asText("")));
                    out.add(AcpClient.McpServer.stdio(name, server.path("command").asText(""), args, env));
                }
            });
        } catch (IOException e) {
            log.warn("session {}: ignoring unreadable MCP config: {}", request.sessionId(), e.getMessage());
        }
        return out;
    }

    private static String modelOf(AgentRunRequest request) {
        return request.model() == null || request.model().isBlank() ? "default" : request.model();
    }

    private static String rpcError(JsonNode message) {
        JsonNode error = message.path("error");
        String text = error.path("message").asText("");
        if (!text.isBlank()) {
            return text;
        }
        return error.isMissingNode() ? "JSON-RPC error" : error.toString();
    }

    private static void emit(AgentEventSink sink, AgentRunRequest request, long seq, AgentEventType type, String payload) {
        sink.emit(new AgentEvent(request.sessionId(), null, seq, type, payload, Instant.now()));
    }
}
