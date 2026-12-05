package com.superagent.runtime.cli;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.superagent.core.chat.AgentEvent;
import com.superagent.core.chat.AgentEventSink;
import com.superagent.core.chat.AgentEventType;
import com.superagent.core.chat.AgentRunRequest;
import com.superagent.core.chat.AgentRunner;
import com.superagent.core.chat.AgentType;
import com.superagent.core.chat.Cancellation;
import com.superagent.core.chat.ImageAttachment;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * {@link AgentRunner} for Claude Code. Spawns the {@code claude} CLI in
 * non-interactive streaming mode, reads its NDJSON output line by line, and
 * emits normalised {@link AgentEvent}s as they arrive.
 *
 * <p>Session continuity: the first turn passes {@code --session-id} using the
 * SuperAgent session id (a UUID), so the Claude session id equals ours;
 * follow-up turns pass {@code --resume} to continue the same conversation in the
 * same working directory.
 */
@Component
public class ClaudeCliAgentRunner implements AgentRunner {

    private static final Logger log = LoggerFactory.getLogger(ClaudeCliAgentRunner.class);
    private static final ObjectMapper JSON = new ObjectMapper();

    private final String command;
    private final long timeoutSeconds;
    private CliPaths cliPaths; // null in tests: the command runs from the process PATH as given

    /** Run the CLI from the shared search path, so one the Models page installed (e.g. on a private Node) is found. */
    @Autowired(required = false)
    void setCliPaths(CliPaths cliPaths) {
        this.cliPaths = cliPaths;
    }
    /** Claude's stderr when {@code --session-id} names a conversation an earlier (failed) first turn already began. */
    private static final String SESSION_IN_USE = "is already in use";
    /** How an attempt ended when the run should be tried again a different way. */
    private enum Retry { NONE, NEW_CONVERSATION, RESUME }

    /** Claude's error when {@code --resume} names a session it has no conversation for. */
    private static final String NO_CONVERSATION = "No conversation found with session ID";

    /** Conversations' CLIs kept running between turns; null = every turn starts its own. */
    private ClaudeWarmSessions warm;
    private final ClaudeUsageLedger ledger = new ClaudeUsageLedger();

    public ClaudeCliAgentRunner(
            @Value("${superagent.agent.claude.command:claude}") String command,
            @Value("${superagent.agent.claude.timeout-seconds:600}") long timeoutSeconds) {
        this.command = command;
        this.timeoutSeconds = timeoutSeconds;
    }

    @Autowired
    void setWarmSessions(@Value("${superagent.agent.claude.warm.enabled:true}") boolean enabled,
                         @Value("${superagent.agent.claude.warm.idle-minutes:10}") long idleMinutes,
                         @Value("${superagent.agent.claude.warm.max:20}") int max,
                         org.springframework.beans.factory.ObjectProvider<com.superagent.runtime.mcp.McpGrants> grants) {
        this.warm = enabled ? new ClaudeWarmSessions(this, grants.getIfAvailable(), java.time.Duration.ofMinutes(idleMinutes), max)
                : null;
    }

    /** Tests: keep the CLI running between turns. */
    ClaudeWarmSessions enableWarm(com.superagent.runtime.mcp.McpGrants grants, java.time.Duration idle, int max) {
        warm = new ClaudeWarmSessions(this, grants, idle, max);
        return warm;
    }

    @jakarta.annotation.PreDestroy
    void stopWarm() {
        if (warm != null) {
            warm.closeAll();
        }
    }

    @Override
    public void runChat(AgentRunRequest request, AgentEventSink sink, Cancellation cancellation) {
        if (warm == null || !warm.run(request, sink, cancellation)) {
            run(request, sink, cancellation);
        }
    }

    long timeoutSeconds() {
        return timeoutSeconds;
    }

    /** Where the CLI runs and with what: the search path and the run's endpoint and key. */
    ProcessBuilder processFor(List<String> cmd, AgentRunRequest request) {
        ProcessBuilder pb = new ProcessBuilder(cmd).directory(new File(request.workspaceDir())).redirectErrorStream(false);
        com.superagent.core.security.ChildEnvironment.limit(pb); // none of the server's secrets for the agent's shell
        if (cliPaths != null) {
            cliPaths.apply(pb);
        }
        applyEnvironment(pb, request);
        return com.superagent.runtime.sandbox.RunSandbox.current().confine(pb, java.nio.file.Path.of(request.workspaceDir()), request.addDirs());
    }

    @Override
    public AgentType type() {
        return AgentType.CLAUDE;
    }

    /**
     * Points this run at the pool entry's endpoint and key. The server's own Anthropic variables are cleared
     * first: Claude Code prefers an API key over a token, so a leftover one would silently win over the choice.
     */
    /** The run's endpoint and key; a subclass running Claude Code against another vendor adds what it needs. */
    protected void applyEnvironment(ProcessBuilder pb, AgentRunRequest request) {
        applyCredential(pb, request.credential());
        pinHelperModelsToRun(pb.environment(), request);
        // Another company's runs keep their own config dir (transcripts, settings, login), not the operator's ~/.claude.
        java.nio.file.Path companyConfig = CliHomes.companyConfig("claude");
        if (companyConfig != null) {
            pb.environment().put("CLAUDE_CONFIG_DIR", companyConfig.toString());
        }
        // No update check, telemetry or error reporting on each run: measured 4.7s → 3.2s to the CLI's first event.
        pb.environment().put("CLAUDE_CODE_DISABLE_NONESSENTIAL_TRAFFIC", "1");
        // Some platform tools take minutes (transcribing an hour of audio).
        pb.environment().put("MCP_TOOL_TIMEOUT", String.valueOf(com.superagent.runtime.mcp.McpGrants.TOOL_TIMEOUT_SECONDS * 1000L));
        applyContextLimits(pb);
        if (request.thinkingTokens() != null) {
            pb.environment().put("MAX_THINKING_TOKENS", String.valueOf(request.thinkingTokens()));
        }
    }

    /** What a command prints is kept in the conversation and re-read on every later request: cap it at this. */
    static final int BASH_OUTPUT_CHARS = 12_000;
    /** An MCP tool's result, likewise (in tokens). */
    static final int MCP_OUTPUT_TOKENS = 8_000;
    /**
     * Compact when the conversation reaches this share of the window, instead of near the end: every request re-reads
     * the whole conversation, so a long turn at 190k tokens costs about twice as much per request as one kept at 100k.
     */
    static final int AUTOCOMPACT_PERCENT = 55;

    /**
     * Keeps a long run's context, and so the cost of each of its requests, down. The output that's cut is the middle of
     * a long log; the CLI keeps its head and tail, which is where a build's or a test's result is.
     */
    static void applyContextLimits(ProcessBuilder pb) {
        var env = pb.environment();
        env.putIfAbsent("BASH_MAX_OUTPUT_LENGTH", String.valueOf(BASH_OUTPUT_CHARS));
        env.putIfAbsent("MAX_MCP_OUTPUT_TOKENS", String.valueOf(MCP_OUTPUT_TOKENS));
        env.putIfAbsent("CLAUDE_AUTOCOMPACT_PCT_OVERRIDE", String.valueOf(AUTOCOMPACT_PERCENT));
    }

    static void applyCredential(ProcessBuilder pb, com.superagent.core.chat.RunCredential credential) {
        if (credential == null) {
            return;
        }
        var env = pb.environment();
        env.remove("ANTHROPIC_API_KEY");
        env.remove("ANTHROPIC_AUTH_TOKEN");
        env.remove("ANTHROPIC_BASE_URL");
        if (credential.baseUrl() != null) {
            env.put("ANTHROPIC_BASE_URL", credential.baseUrl());
        }
        env.put(credential.bearer() ? "ANTHROPIC_AUTH_TOKEN" : "ANTHROPIC_API_KEY", credential.apiKey());
    }

    /**
     * Managed runs: Claude Code's helper / Haiku side-calls would otherwise request a different model id than the
     * run token was issued for. Point those env slots at this turn's model so they stay on the same grant.
     */
    static void pinHelperModelsToRun(java.util.Map<String, String> env, AgentRunRequest request) {
        var credential = request.credential();
        String model = request.model();
        if (credential == null || !credential.bearer() || credential.baseUrl() == null
                || model == null || model.isBlank()) {
            return;
        }
        env.put("ANTHROPIC_SMALL_FAST_MODEL", model);
        env.put("ANTHROPIC_DEFAULT_HAIKU_MODEL", model);
        env.put("ANTHROPIC_DEFAULT_SONNET_MODEL", model);
        env.put("ANTHROPIC_DEFAULT_OPUS_MODEL", model);
    }

    @Override
    public void run(AgentRunRequest request, AgentEventSink sink, Cancellation cancellation) {
        AtomicLong seq = new AtomicLong();
        Retry retry = attempt(request, sink, cancellation, seq);
        if (retry == Retry.RESUME && !cancellation.isCancelled()) {
            // A first turn that failed (e.g. on a rejected key) already began this session's conversation, so a
            // retry under the same --session-id is refused: continue that conversation instead.
            log.info("session {}: conversation already started by an earlier attempt; resuming it", request.sessionId());
            retry = attempt(request.withAgentSessionId(request.sessionId()), sink, cancellation, seq);
        }
        if (retry == Retry.NEW_CONVERSATION && !cancellation.isCancelled()) {
            // The session's conversation is gone from this Claude config (cleaned up, or written under
            // another config dir). Start a new conversation under the SAME session id so the task keeps
            // its session and workspace; only the earlier conversation context is lost.
            log.warn("session {}: no conversation to resume; starting a new one under the same session id",
                    request.sessionId());
            sink.emit(new AgentEvent(request.sessionId(), null, seq.getAndIncrement(), AgentEventType.THINKING,
                    "Previous conversation for this session was not found; continuing in a new conversation "
                            + "(same session id, same workspace — earlier context is not available).",
                    Instant.now()));
            attempt(request.withAgentSessionId(null), sink, cancellation, seq);
        }
    }

    /** One CLI invocation. Returns true when a resume failed only because the conversation doesn't exist. */
    private Retry attempt(AgentRunRequest request, AgentEventSink sink, Cancellation cancellation, AtomicLong seq) {
        boolean conversationMissing = false;
        boolean concluded = false; // a RESULT or ERROR came through: the run said how it ended
        StringBuilder stderrTail = new StringBuilder();
        String stdinMessage;
        try {
            stdinMessage = request.images().isEmpty() ? null : stdinMessage(request);
        } catch (IOException e) {
            emitError(sink, request, seq.getAndIncrement(), "Cannot read attached image: " + e.getMessage());
            return Retry.NONE;
        }
        Path settingsFile;
        try {
            settingsFile = writeRunSettings(request);
        } catch (IOException e) {
            // Without it the machine's own config could send this key to another endpoint: don't run.
            emitError(sink, request, seq.getAndIncrement(), "Cannot prepare the run's settings: " + e.getMessage());
            return Retry.NONE;
        }
        Path mcpConfigFile = writeMcpConfig(request);
        List<String> cmd = buildCommand(request, mcpConfigFile, settingsFile);
        // Never log the prompt: with images it's on stdin; otherwise it's the last argv entry.
        log.info("session {} running: {} (cwd={}, images={})", request.sessionId(),
                String.join(" ", stdinMessage != null ? cmd : cmd.subList(0, cmd.size() - 1)),
                request.workspaceDir(), request.images().size());

        ProcessBuilder pb = processFor(cmd, request);

        Process process;
        try {
            process = CliProcesses.track(pb.start());
            if (stdinMessage != null) {
                try (OutputStream stdin = process.getOutputStream()) {
                    stdin.write(stdinMessage.getBytes(StandardCharsets.UTF_8));
                }
            }
        } catch (IOException e) {
            emitError(sink, request, seq.getAndIncrement(), "Failed to start agent: " + e.getMessage());
            deleteQuietly(mcpConfigFile);
            deleteQuietly(settingsFile);
            return Retry.NONE;
        }

        // Let the orchestrator stop this turn by killing the subprocess.
        cancellation.onCancel(() -> CliProcesses.kill(process)); // with its children: a tool it started must not live on

        Thread stderr = new Thread(() -> drainStderr(process.getErrorStream(), request.sessionId(), stderrTail),
                "claude-stderr-" + request.sessionId());
        stderr.setDaemon(true);
        stderr.start();

        ClaudeStreamParser parser = new ClaudeStreamParser(); // per run: it tracks this run's token usage
        String conversation = null;
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isBlank()) {
                    continue;
                }
                Optional<ClaudeStreamParser.ParsedEvent> parsed = parser.parse(line);
                if (parsed.isEmpty()) {
                    continue;
                }
                ClaudeStreamParser.ParsedEvent e = parsed.get();
                if (e.type() == AgentEventType.ERROR && !request.isFirstTurn()
                        && e.payload().contains(NO_CONVERSATION)) {
                    conversationMissing = true; // handled by run(): retried as a new conversation
                    continue;
                }
                for (String denial : e.permissionDenials()) {
                    sink.emit(new AgentEvent(request.sessionId(), null, seq.getAndIncrement(),
                            AgentEventType.TOOL_RESULT, "Permission denied: " + denial, Instant.now()));
                }
                sink.emit(new AgentEvent(request.sessionId(), null, seq.getAndIncrement(), e.type(), e.payload(), Instant.now()));
                concluded |= e.type() == AgentEventType.RESULT || e.type() == AgentEventType.ERROR;
                if (e.type() == AgentEventType.SYSTEM) {
                    conversation = e.payload();
                }
                if (e.usage() != null) {
                    emitUsage(request, sink, seq, e.usage());
                }
            }
            if (!process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                emitError(sink, request, seq.getAndIncrement(), "Agent timed out after " + timeoutSeconds + "s");
                return Retry.NONE;
            }
            int code = process.exitValue();
            if (code != 0) {
                log.warn("session {} claude exited with code {}", request.sessionId(), code);
                if (!concluded && !conversationMissing && !cancellation.isCancelled()) {
                    stderr.join(2000); // let the drain finish the last lines
                    String why;
                    synchronized (stderrTail) {
                        why = stderrTail.toString().strip();
                    }
                    if (request.isFirstTurn() && why.contains(SESSION_IN_USE)) {
                        return Retry.RESUME;
                    }
                    // Exited without a result: say why (stderr) instead of ending in a silent, empty reply.
                    emitError(sink, request, seq.getAndIncrement(),
                            "claude exited with code " + code + (why.isEmpty() ? "" : ": " + why));
                }
            }
        } catch (IOException e) {
            process.destroyForcibly();
            // A turn the platform ended on purpose (its tool budget, a stop) closes the stream: not a failure.
            if (!cancellation.isCancelled()) {
                emitError(sink, request, seq.getAndIncrement(), "Agent run failed: " + e.getMessage());
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            process.destroyForcibly();
            if (!cancellation.isCancelled()) {
                emitError(sink, request, seq.getAndIncrement(), "Agent run interrupted");
            }
        } finally {
            deleteQuietly(mcpConfigFile);
            deleteQuietly(settingsFile);
            emitUnreported(request, sink, seq, parser, conversation);
        }
        return conversationMissing ? Retry.NEW_CONVERSATION : Retry.NONE;
    }

    /** The turn's tokens and cost from its result: this turn's share only, not the conversation's running totals. */
    void emitUsage(AgentRunRequest request, AgentEventSink sink, AtomicLong seq, ClaudeStreamParser.ResultUsage usage) {
        ClaudeUsageLedger.Turn turn = ledger.settle(usage, request.isFirstTurn());
        if (turn.costUsd() != null) {
            sink.emit(new AgentEvent(request.sessionId(), null, seq.getAndIncrement(),
                    AgentEventType.USAGE, String.valueOf(turn.costUsd()), Instant.now()));
        }
        Tokens.emit(sink, request.sessionId(), seq.getAndIncrement(), Tokens.withRequests(
                Tokens.withContext(withModel(turn.tokens(), request.model()), usage.contextTokens()), usage.requests()));
    }

    /** Stopped, timed out or crashed before its result: what the calls so far used is still billed. */
    void emitUnreported(AgentRunRequest request, AgentEventSink sink, AtomicLong seq, ClaudeStreamParser parser,
                        String conversation) {
        List<com.superagent.core.usage.TokenUsage> used = parser.unreportedTokens();
        if (!used.isEmpty()) {
            ledger.forget(conversation);
            Tokens.emit(sink, request.sessionId(), seq.getAndIncrement(), Tokens.withRequests(
                    Tokens.withContext(withModel(used, request.model()), parser.contextTokens()), parser.requests()));
        }
    }

    /** Usage the CLI didn't name a model for runs on the one requested (or, with none, the CLI's own default). */
    static List<com.superagent.core.usage.TokenUsage> withModel(List<com.superagent.core.usage.TokenUsage> usage, String model) {
        String fallback = model == null || model.isBlank() ? "default" : model;
        return usage.stream().map(u -> u.model() != null ? u : new com.superagent.core.usage.TokenUsage(fallback, u.input(),
                u.cacheRead(), u.cacheWrite(), u.cacheWrite1h(), u.output(), u.reasoning(), u.cliCostUsd())).toList();
    }

    /**
     * The hosts a sandboxed Claude command may reach: any under these top-level domains (no bare "*" there). Not this
     * machine's own ports: the server, its database and the CLI's MCP calls (made by the CLI, not its commands).
     */
    static final List<String> OPEN_WEB = List.of("*.com", "*.org", "*.net", "*.io", "*.dev", "*.ai", "*.co", "*.cn",
            "*.app", "*.edu", "*.gov", "*.me", "*.sh", "*.cloud", "*.tech", "*.info", "*.xyz", "*.us", "*.uk", "*.de",
            "*.jp", "*.hk", "*.tw", "*.sg", "*.top", "github.com", "gitee.com", "npmjs.org", "pypi.org");

    /** Claude Code's own tools by name; an allowlist entry may narrow one, as in {@code Bash(git:*)}. */
    static final java.util.Set<String> BUILT_IN_TOOLS = java.util.Set.of("Bash", "Read", "Edit", "Write", "MultiEdit",
            "Glob", "Grep", "NotebookEdit", "WebFetch", "WebSearch", "TodoWrite", "Task", "Agent");

    /** The built-in tools an allowlist names, in its order; empty (no built-in tools at all) when it names none. */
    static List<String> builtInTools(List<String> allowed) {
        return allowed.stream().map(t -> t.contains("(") ? t.substring(0, t.indexOf('(')) : t).map(String::strip)
                .filter(BUILT_IN_TOOLS::contains).distinct().toList();
    }

    // Package-private for unit testing of the argv assembly (persona injection, flag ordering).
    List<String> buildCommand(AgentRunRequest request, Path mcpConfigFile) {
        return buildCommand(request, mcpConfigFile, null);
    }

    List<String> buildCommand(AgentRunRequest request, Path mcpConfigFile, Path settingsFile) {
        return buildCommand(request, mcpConfigFile, settingsFile, false);
    }

    /** {@code kept}: the CLI stays running and reads each turn's message from stdin. */
    List<String> buildCommand(AgentRunRequest request, Path mcpConfigFile, Path settingsFile, boolean kept) {
        List<String> cmd = new ArrayList<>();
        cmd.add(command);
        cmd.add("-p");
        cmd.add("--output-format");
        cmd.add("stream-json");
        cmd.add("--include-partial-messages");
        cmd.add("--verbose");

        if (request.model() != null && !request.model().isBlank()) {
            cmd.add("--model");
            cmd.add(request.model());
        }
        if (request.effort() != null) {
            cmd.add("--effort");
            cmd.add(request.effort());
        }

        // A new conversation also gets the agent's memory; a resumed one already has its history.
        String systemPrompt = request.isFirstTurn() ? request.systemPromptWithMemory() : request.systemPrompt();
        if (systemPrompt != null && !systemPrompt.isBlank()) {
            cmd.add("--append-system-prompt");
            cmd.add(systemPrompt);
        }

        if (mcpConfigFile != null) {
            cmd.add("--mcp-config");
            cmd.add(mcpConfigFile.toString());
        }
        for (String dir : request.addDirs()) {
            cmd.add("--add-dir"); // the configured code directories: its file tools may edit there, not only the workspace
            cmd.add(dir);
        }
        // Only the run's own MCP servers: not whatever the server's account set up for itself (slower to start, and
        // not the company's to hand an agent).
        cmd.add("--strict-mcp-config");

        if (request.isFirstTurn()) {
            cmd.add("--session-id");
            cmd.add(request.sessionId());
        } else {
            cmd.add("--resume");
            cmd.add(request.agentSessionId());
        }

        if (request.skipPermissions()) {
            log.warn("session {} starting with --dangerously-skip-permissions: the agent may run any tool "
                    + "without approval. Enable superagent.agent.skip-permissions only in an isolated sandbox.",
                    request.sessionId());
            cmd.add("--dangerously-skip-permissions");
        } else if (request.allowedTools() != null && !request.allowedTools().isEmpty()) {
            cmd.add("--allowedTools");
            cmd.add(String.join(" ", request.allowedTools()));
            // Load only the built-in tools the run may use: each one's description rides along with every request
            // (the CLI loads them all by default), and a tool it isn't allowed is only ever a denied attempt.
            cmd.add("--tools");
            cmd.add(String.join(",", builtInTools(request.allowedTools())));
        }

        if (settingsFile != null) {
            cmd.add("--settings");
            cmd.add(settingsFile.toString());
        }
        if (kept || !request.images().isEmpty()) {
            // Images can only travel as content blocks, so the whole message goes on stdin instead.
            cmd.add("--input-format");
            cmd.add("stream-json");
            return cmd;
        }
        // End-of-options separator: the CLI treats everything after "--" as a
        // positional argument, so a user prompt that begins with "-" or "--"
        // cannot be smuggled in as a CLI flag (argv flag injection).
        cmd.add("--");
        cmd.add(request.prompt());
        return cmd;
    }

    /** The prompt plus its images as one stream-json user message (one line, then stdin closes). */
    String stdinMessage(AgentRunRequest request) throws IOException {
        ObjectNode message = JSON.createObjectNode();
        message.put("type", "user");
        ObjectNode inner = message.putObject("message");
        inner.put("role", "user");
        ArrayNode content = inner.putArray("content");
        for (ImageAttachment image : request.images()) {
            ObjectNode source = content.addObject().put("type", "image").putObject("source");
            source.put("type", "base64");
            source.put("media_type", image.mediaType());
            source.put("data", Base64.getEncoder().encodeToString(Files.readAllBytes(Path.of(image.path()))));
        }
        if (request.prompt() != null && !request.prompt().isBlank()) {
            content.addObject().put("type", "text").put("text", request.prompt());
        }
        return JSON.writeValueAsString(message) + "\n";
    }

    private void emitError(AgentEventSink sink, AgentRunRequest request, long seq, String message) {
        log.error("session {} agent error: {}", request.sessionId(), message);
        sink.emit(new AgentEvent(request.sessionId(), null, seq, AgentEventType.ERROR, message, Instant.now()));
    }

    /**
     * This run's own settings, for {@code --settings} (null if it needs none). The endpoint and key go here as well
     * as in the environment because a CLI's settings files outrank its environment: a relay in the machine's or the
     * workspace's settings would otherwise take the run, and the key with it. A file, since keys never go in argv.
     */
    static Path writeRunSettings(AgentRunRequest request) throws IOException {
        var credential = request.credential();
        boolean confine = com.superagent.runtime.sandbox.RunSandbox.current().claudeOwnSandbox();
        if (credential == null && request.images().isEmpty() && !confine) {
            return null;
        }
        var root = JSON.createObjectNode();
        if (confine) {
            // Commands may write only the workspace and the --add-dir directories (the configured code directories).
            // Its network allowlist takes hosts, not "everything": the common top-level domains keep the open web as
            // reachable as before (no prompt to ask in -p mode, so an unlisted host is simply refused).
            var sandbox = root.putObject("sandbox");
            sandbox.put("enabled", true);
            sandbox.put("autoAllowBashIfSandboxed", true);
            sandbox.put("allowUnsandboxedCommands", false);
            var hosts = sandbox.putObject("network").putArray("allowedDomains");
            OPEN_WEB.forEach(hosts::add);
        }
        if (!request.images().isEmpty()) {
            // The Claude gateway rejects image requests from a CLI with Artifacts on ("request is not
            // representable on this edge"); turn it off for this run only, not in the host's settings.
            root.put("enableArtifact", false);
        }
        if (credential != null) {
            var env = root.putObject("env");
            if (credential.baseUrl() != null) {
                env.put("ANTHROPIC_BASE_URL", credential.baseUrl());
            }
            // Blank the other one: set in a settings file, it would win or be sent alongside.
            env.put("ANTHROPIC_API_KEY", credential.bearer() ? "" : credential.apiKey());
            env.put("ANTHROPIC_AUTH_TOKEN", credential.bearer() ? credential.apiKey() : "");
            if (credential.bearer() && credential.baseUrl() != null
                    && request.model() != null && !request.model().isBlank()) {
                String model = request.model();
                env.put("ANTHROPIC_SMALL_FAST_MODEL", model);
                env.put("ANTHROPIC_DEFAULT_HAIKU_MODEL", model);
                env.put("ANTHROPIC_DEFAULT_SONNET_MODEL", model);
                env.put("ANTHROPIC_DEFAULT_OPUS_MODEL", model);
            }
        }
        Path file = CliHomes.tempFile("superagent-settings-", ".json"); // owner-only: it can hold a key
        Files.writeString(file, JSON.writeValueAsString(root), StandardCharsets.UTF_8);
        return file;
    }

    /** Writes the request's MCP config (if any) to a temp file the CLI reads via {@code --mcp-config}. */
    Path writeMcpConfig(AgentRunRequest request) {
        if (request.mcpConfig() == null || request.mcpConfig().isBlank()) {
            return null;
        }
        try {
            Path file = CliHomes.tempFile("superagent-mcp-", ".json");
            Files.writeString(file, request.mcpConfig(), StandardCharsets.UTF_8);
            return file;
        } catch (IOException e) {
            log.warn("session {} could not write mcp config, continuing without it: {}",
                    request.sessionId(), e.getMessage());
            return null;
        }
    }

    void deleteQuietly(Path file) {
        if (file == null) {
            return;
        }
        try {
            Files.deleteIfExists(file);
        } catch (IOException e) {
            log.debug("could not delete temp file {}: {}", file, e.getMessage());
        }
    }

    /** Logs stderr and keeps its last ~2 KB, to explain a run that exits without a result. */
    void drainStderr(InputStream stream, String sessionId, StringBuilder tail) {
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                log.debug("session {} claude stderr: {}", sessionId, line);
                synchronized (tail) {
                    tail.append(line).append('\n');
                    if (tail.length() > 2048) {
                        tail.delete(0, tail.length() - 2048);
                    }
                }
            }
        } catch (IOException e) {
            log.debug("session {} stderr drain ended: {}", sessionId, e.getMessage());
        }
    }
}
