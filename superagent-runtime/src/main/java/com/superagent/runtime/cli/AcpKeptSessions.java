package com.superagent.runtime.cli;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.superagent.core.chat.AgentEvent;
import com.superagent.core.chat.AgentEventSink;
import com.superagent.core.chat.AgentEventType;
import com.superagent.core.chat.AgentRunRequest;
import com.superagent.core.chat.Cancellation;
import com.superagent.core.process.LaunchedProcess;
import com.superagent.core.usage.TokenUsage;
import com.superagent.core.workspace.WorkspaceRef;
import com.superagent.runtime.acp.AcpClient;
import com.superagent.runtime.acp.AcpEventMapper;
import com.superagent.runtime.mcp.McpGrants;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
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
 * next message at once. One per session, closed after it sits idle, when the pool is full or when its Worker is
 * (v0.4 §5), and restarted whenever what it was started with changes (model, key, tools, MCP servers).
 *
 * <p>It is started through the process launcher like any turn, so it runs where the conversation's workspace is (this
 * server or a Worker), sandboxed and with its config staged there; this server keeps only the pipe to it. It works
 * on the workspace with its own tools, where it runs: this server answers no file reads or writes for it (v0.4 §3).
 *
 * <p>The MCP token is fixed when the process starts but grants are per turn: during a turn the standing token stands
 * in for that turn's grant ({@link McpGrants#standIn}), and between turns it stands for nothing. A CLI whose ACP
 * reports no usage gets its turn's tokens from {@link Profile#loggedTokens}, which reads what the CLI logged itself.
 *
 * <p>Whatever can't be kept (it fails to start, the CLI doesn't speak ACP, its Worker went away, the user stops the
 * turn) falls back to, or leaves the next turn to, the ordinary one-shot run; nothing here changes what a turn does,
 * only how fast it starts.
 */
final class AcpKeptSessions {

    /** What differs from one ACP CLI to another: how it starts and what it reports. */
    interface Profile {
        /** "kimi", "grok": used in logs and messages. */
        String label();

        /** Starts the CLI in its ACP mode for this conversation: its command, env and config, where its turns run. */
        LaunchedProcess start(AgentRunRequest request) throws IOException;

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
        default Object logsBefore(AgentRunRequest request) {
            return null;
        }

        /** The tokens the CLI logged during the turn, when its ACP says nothing. */
        default List<TokenUsage> loggedTokens(AgentRunRequest request, Object before) {
            return List.of();
        }

        /** What a conversation started fresh carries in its first message. */
        default String systemPrompt(AgentRunRequest request) {
            return request.systemPromptWithMemory();
        }
    }

    private static final Logger log = LoggerFactory.getLogger(AcpKeptSessions.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    /** After this many failed starts on one machine the CLI evidently doesn't speak ACP there: stop paying for it. */
    private static final int START_FAILURES = 3;

    private final Profile profile;
    private final McpGrants grants; // null in tests without MCP
    private final Duration idle;
    private final int max;
    /** Idle kept CLIs by session, least recently used first; a CLI is taken out while it runs a turn. */
    private final Map<String, Kept> idleBySession = new LinkedHashMap<>(16, 0.75f, true);
    /** Failed starts in a row, by machine: a CLI missing on one Worker says nothing about another. */
    private final Map<String, Integer> startFailures = new HashMap<>();
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "acp-kept");
        t.setDaemon(true);
        return t;
    });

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
        String machine = machineOf(request);
        if (failures(machine) >= START_FAILURES || (request.credential() == null && !request.localAccount())) {
            return false; // it isn't speaking ACP there, or this company has no key: the ordinary run says so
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
                kept = start(request, fingerprint, machine);
            } catch (IOException | RuntimeException e) {
                failed(machine, true);
                log.warn("session {}: could not keep {} running ({}); running the turn the ordinary way",
                        request.sessionId(), profile.label(),
                        e.getClass().getSimpleName() + (e.getMessage() == null ? "" : ": " + e.getMessage()));
                return false;
            }
            failed(machine, false);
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

    /** Closes the idle ones on {@code worker} (it's full: v0.4 §5); how many. */
    int closeIdleOn(String worker) {
        List<Kept> closing = new ArrayList<>();
        synchronized (idleBySession) {
            idleBySession.values().removeIf(k -> {
                boolean on = worker.equals(k.machine);
                if (on) {
                    closing.add(k);
                }
                return on;
            });
        }
        closing.forEach(Kept::close);
        if (!closing.isEmpty()) {
            log.info("Worker {} is full: closed {} idle kept {}", worker, closing.size(), profile.label());
        }
        return closing.size();
    }

    private int failures(String machine) {
        synchronized (startFailures) {
            return startFailures.getOrDefault(machine, 0);
        }
    }

    private void failed(String machine, boolean failed) {
        synchronized (startFailures) {
            if (failed) {
                startFailures.merge(machine, 1, Integer::sum);
            } else {
                startFailures.remove(machine);
            }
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

    private Kept start(AgentRunRequest request, String fingerprint, String machine) throws IOException {
        // Its config stays as long as the kept process does: the launcher removes it when the process ends.
        LaunchedProcess process = profile.start(request);
        log.info("session {}: started kept {} {} on {}", request.sessionId(), profile.label(), process.pid(), machine);
        Kept kept = new Kept(process, fingerprint, request.sessionId(), machine, McpGrants.tokenIn(request.mcpConfig()));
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

    /** The machine a conversation's turns run on: this server ({@code local}) or a Worker's id. */
    static String machineOf(AgentRunRequest request) {
        WorkspaceRef ws = WorkspaceRef.of(request.workspaceDir());
        return ws == null ? WorkspaceRef.LOCAL : ws.worker();
    }

    /**
     * What the CLI was started with, except what differs from turn to turn by design: the message, the memory a
     * conversation starts from, whether it's resuming, and SuperAgent's own MCP token (it stands in for each turn's).
     */
    static String fingerprint(AgentRunRequest request) {
        StringBuilder sb = new StringBuilder();
        sb.append(request.workspaceDir()).append('\n').append(request.model()).append('\n').append(request.effort()).append('\n')
                .append(request.allowedTools()).append('\n').append(request.skipPermissions()).append('\n')
                .append(request.localAccount()).append('\n');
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
        private final LaunchedProcess process;
        private final AcpClient client;
        private final String fingerprint;
        private final String token;
        private final String machine;
        private final StringBuilder stderrTail = new StringBuilder();
        private String acpSession;
        private boolean fresh = true; // no prior conversation in this process: the first prompt carries the memory
        private volatile Instant lastUsed = Instant.now();

        Kept(LaunchedProcess process, String fingerprint, String sessionName, String machine, String token) {
            this.process = process;
            this.client = new AcpClient(process, Duration.ofSeconds(profile.timeoutSeconds()));
            this.fingerprint = fingerprint;
            this.machine = machine;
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
            return process.alive();
        }

        /**
         * Ends it, with its children, and waits until it has: what it staged (its config) is removed then, and the
         * next one for this conversation stages the same paths.
         */
        void close() {
            client.close();
            try {
                if (!process.waitFor(Duration.ofSeconds(10))) {
                    log.warn("kept {} {} did not end within 10s of being closed", profile.label(), process.pid());
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        private void initialize() {
            ObjectNode params = JSON.createObjectNode();
            params.put("protocolVersion", AcpClient.PROTOCOL_VERSION);
            ObjectNode capabilities = params.putObject("clientCapabilities");
            capabilities.putObject("fs").put("readTextFile", false).put("writeTextFile", false);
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
                discardReplay();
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

        /**
         * {@code session/load} replays the conversation as updates: what was said in earlier turns, not this one's.
         * Nothing else can be asked of it before this turn's prompt, so all of it goes.
         */
        private void discardReplay() {
            try {
                AcpClient.Message message;
                while ((message = client.take(Duration.ofMillis(200))) != null) {
                    if (message.json().has("id") && message.method() != null) {
                        client.respondError(message.id(), -32601, "not now: " + message.method());
                    }
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        /** One {@code session/new} or {@code session/load}; the session id back, or null. */
        private String session(AgentRunRequest request, String method, String sessionId) {
            ObjectNode params = AcpClient.mcpServers(GrokAcpAgentRunner.mcpServers(request));
            WorkspaceRef ws = WorkspaceRef.of(request.workspaceDir());
            params.put("cwd", ws == null ? request.workspaceDir() : ws.root()); // the path where it runs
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
                if (id.isBlank() && sessionId != null) {
                    id = sessionId; // session/load answers with an empty result: the session is the one asked for
                }
                return id.isBlank() ? null : id;
            } catch (RuntimeException e) {
                log.info("session {}: {} {} failed: {}", request.sessionId(), profile.label(), method, e.getMessage());
                return null;
            }
        }

        /** The turn: the prompt, the updates it streams, and the permissions it asks for. */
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
            String current = McpGrants.tokenIn(request.mcpConfig());
            if (grants != null && token != null && current != null) {
                grants.standIn(token, current);
            }
            cancellation.onCancel(this::close);
            ScheduledFuture<?> deadline = timer.schedule(this::close, profile.timeoutSeconds(), TimeUnit.SECONDS);
            StringBuilder text = new StringBuilder();
            AtomicBoolean usageReported = new AtomicBoolean();
            Object logsBefore = profile.logsBefore(request);
            try {
                CompletableFuture<AcpClient.Message> answer = client.request("session/prompt",
                        AcpEventMapper.prompt(acpSession, promptText(request)));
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
                drainLate(request, sink, seq, text, usageReported);
                JsonNode message = answer.orTimeout(Math.max(1, (until - System.nanoTime()) / 1_000_000),
                        TimeUnit.MILLISECONDS).join().json();
                if (message.has("error")) {
                    emit(sink, request, seq.getAndIncrement(), AgentEventType.ERROR,
                            profile.label() + " turn failed: " + rpcError(message));
                    return false;
                }
                String stopReason = message.path("result").path("stopReason").asText("");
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
                    List<TokenUsage> tokens = profile.loggedTokens(request, logsBefore);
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
                if (grants != null && token != null) {
                    grants.release(token);
                }
            }
        }

        /** Updates that raced the prompt's response. */
        private void drainLate(AgentRunRequest request, AgentEventSink sink, AtomicLong seq, StringBuilder text,
                               AtomicBoolean usageReported) {
            try {
                AcpClient.Message late;
                while ((late = client.take(Duration.ofMillis(50))) != null) {
                    handle(request, sink, seq, late, text, usageReported);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        /** The user's message; a conversation started fresh carries the system prompt and memory in its first one. */
        private String promptText(AgentRunRequest request) {
            String system = fresh ? profile.systemPrompt(request) : null;
            return system == null || system.isBlank() ? request.prompt() : system + "\n\n---\n\n" + request.prompt();
        }

        /** Handles one message from the agent: an update, or a permission request. */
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
            } else if ("session/request_permission".equals(method)) {
                answerPermission(request, sink, seq, message);
            } else if (message.json().has("id") && method != null) {
                // fs/* and terminal/* were declared unsupported: say so rather than leave it waiting.
                client.respondError(message.id(), -32601, "not supported by this client: " + method);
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
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(process.stderr(), StandardCharsets.UTF_8))) {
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
