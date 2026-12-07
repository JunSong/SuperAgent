package com.superagent.agent.chat;

import com.superagent.agent.AgentCollabMcpTools;
import com.superagent.agent.log.AgentLogService;
import com.superagent.agent.memory.AgentMemoryService;
import com.superagent.api.ApiPaths;
import com.superagent.api.chat.ChatSegmentDto;
import com.superagent.api.chat.CreateSessionRequest;
import com.superagent.api.chat.ImageUploadDto;
import com.superagent.api.chat.LiveTurnDto;
import com.superagent.api.chat.MessageDto;
import com.superagent.api.chat.SessionDetailDto;
import com.superagent.api.chat.SessionDto;
import com.superagent.api.chat.StreamEventDto;
import com.superagent.core.agent.Agent;
import com.superagent.core.agent.AgentCharacters;
import com.superagent.core.agent.AgentMemberStore;
import com.superagent.core.agent.AgentStatus;
import com.superagent.core.agent.AgentStore;
import com.superagent.core.chat.AgentEvent;
import com.superagent.core.chat.AgentEventSink;
import com.superagent.core.chat.AgentEventType;
import com.superagent.core.chat.AgentRunRequest;
import com.superagent.core.chat.AgentRunner;
import com.superagent.core.chat.AgentType;
import com.superagent.core.chat.Cancellation;
import com.superagent.core.chat.ChatMessage;
import com.superagent.core.chat.ChatSession;
import com.superagent.core.chat.ChatStore;
import com.superagent.core.chat.ImageAttachment;
import com.superagent.core.chat.MessageRole;
import com.superagent.core.chat.ReasoningEffort;
import com.superagent.core.chat.RunCredential;
import com.superagent.core.chat.SessionStatus;
import com.superagent.core.error.ForbiddenException;
import com.superagent.core.gateway.ModelRunLease;
import com.superagent.core.gateway.ModelRunLeaseService;
import com.superagent.core.tenant.TenantContext;
import com.superagent.core.tenant.TenantPaths;
import com.superagent.core.user.UserStore;
import com.superagent.files.FileService;
import com.superagent.platform.tenant.QuotaService;
import com.superagent.skills.SkillService;
import com.superagent.platform.provider.CredentialService;
import com.superagent.platform.provider.EndpointFailures;
import com.superagent.platform.provider.ProviderService;
import com.superagent.platform.settings.SettingsService;
import com.superagent.runtime.attachment.ImageAttachmentStore;
import com.superagent.core.connector.McpServerSpec;
import com.superagent.runtime.mcp.McpGrants;

import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Orchestrates a chat turn: persist the user message, drive the agent, stream
 * every event to the client over SSE, and persist the settled reply.
 *
 * <p>Depends only on the {@link ChatStore} and {@link AgentRunner} SPIs from
 * {@code superagent-core}; the concrete storage backend and CLI runners are
 * contributed by {@code superagent-storage} and {@code superagent-worker} at
 * runtime, so this module stays independent of them.
 */
@Service
public class ChatService implements org.springframework.context.SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(ChatService.class);

    private final ChatStore store;
    private final AgentStore agentStore;
    private final AgentMemberStore members;
    private final UserStore users;
    private final Map<AgentType, AgentRunner> runners = new EnumMap<>(AgentType.class);
    private final Map<String, Cancellation> activeRuns = new ConcurrentHashMap<>();
    /** The turn in flight per agent (or per session, for agent-less chats) — one at a time, visible to every member. */
    private final Map<String, LiveTurn> liveTurns = new ConcurrentHashMap<>();
    /** The stream event that ends a reply the server's shutdown cut short; the page asks the user to send it again. */
    static final String INTERRUPTED = "interrupted";
    static final String SERVER_RESTART = "server_restart";
    private volatile boolean lifecycleRunning;
    private volatile boolean shuttingDown;
    private final ExecutorService executor = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "agent-turn");
        t.setDaemon(true);
        return t;
    });

    private final Path workspaceRoot;
    private final SettingsService settingsService;
    private final ProviderService providerService;
    private CredentialService credentials; // null in tests: runs use the server's environment
    private ModelRunLeaseService modelRunLeases; // null / unmanaged: CLI still gets the company key
    private final ImageAttachmentStore images;
    private final FileService files;
    private final String defaultModel;
    private List<String> allowedTools;
    /** The kinds of task the plugins bring: their confirm tables join the guide, their chat tools the allowlist. */
    private List<com.superagent.plugin.api.TaskKindPlugin> taskKinds = List.of();

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setTaskKinds(List<com.superagent.plugin.api.TaskKindPlugin> kinds) {
        this.taskKinds = List.copyOf(kinds);
        if (mcpGrants != null) {
            List<String> tools = new ArrayList<>(allowedTools);
            kinds.forEach(k -> k.chatTools().stream().filter(t -> !tools.contains(t)).forEach(tools::add));
            this.allowedTools = List.copyOf(tools);
        }
    }
    private final boolean skipPermissions;
    private final long sseTimeoutMs;
    private final McpGrants mcpGrants;   // null = chat agents get no SuperAgent MCP
    private final SkillService skills;
    private final AgentMemoryService memory;
    private final AgentLogService runLog;
    private ChatTaskResults taskResults; // null in tests: no task reports, no task guidance
    private com.superagent.core.provider.ModelRouter modelRouter; // null in tests: the default model, no stand-in

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setModelRouter(com.superagent.core.provider.ModelRouter modelRouter) {
        this.modelRouter = modelRouter;
    }
    private com.superagent.core.usage.UsageRecorder usage; // null in tests: tokens aren't kept
    private com.superagent.core.usage.UsageStore usageStore; // null in tests: compaction isn't inferred from tokens

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setUsageStore(com.superagent.core.usage.UsageStore usageStore) {
        this.usageStore = usageStore;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setUsageRecorder(com.superagent.core.usage.UsageRecorder usage) {
        this.usage = usage;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setTaskResults(ChatTaskResults taskResults) {
        this.taskResults = taskResults;
    }

    /** Task and automation tools exposed by SuperAgent's own MCP server, allowlisted so the chat agent may call them. */
    private static final List<String> SUPERAGENT_MCP_TOOLS = List.of(
            "mcp__superagent__create_task", "mcp__superagent__list_tasks", "mcp__superagent__get_task",
            "mcp__superagent__send_task_message", "mcp__superagent__task_reply", "mcp__superagent__stop_task", "mcp__superagent__delete_task",
            "mcp__superagent__create_automation", "mcp__superagent__list_automations",
            "mcp__superagent__get_automation", "mcp__superagent__update_automation",
            "mcp__superagent__set_automation_enabled", "mcp__superagent__run_automation_now",
            "mcp__superagent__delete_automation", "mcp__superagent__get_current_time");

    public ChatService(
            ChatStore store,
            AgentStore agentStore,
            SettingsService settingsService,
            ProviderService providerService,
            ImageAttachmentStore images,
            FileService files,
            SkillService skills,
            AgentMemoryService memory,
            AgentLogService runLog,
            List<AgentRunner> agentRunners,
            McpGrants mcpGrants,
            AgentMemberStore members,
            UserStore users,
            @Value("${superagent.agent.workspace-dir:./data/workspaces}") String workspaceDir,
            @Value("${superagent.agent.default-model:}") String defaultModel,
            @Value("${superagent.agent.allowed-tools:Read,Glob,Grep,LS,Bash}") String allowedTools,
            @Value("${superagent.agent.skip-permissions:false}") boolean skipPermissions,
            @Value("${superagent.chat.sse-timeout-ms:600000}") long sseTimeoutMs,
            @Value("${superagent.mcp.enabled-in-chat:true}") boolean mcpInChat,
            @Value("${superagent.chat.effort:low}") String chatEffort) {
        this.store = store;
        this.agentStore = agentStore;
        this.members = members;
        this.users = users;
        this.settingsService = settingsService;
        this.providerService = providerService;
        this.images = images;
        this.files = files;
        this.skills = skills;
        this.memory = memory;
        this.runLog = runLog;
        for (AgentRunner runner : agentRunners) {
            this.runners.put(runner.type(), runner);
        }
        this.workspaceRoot = Path.of(workspaceDir).toAbsolutePath().normalize();
        this.chatEffort = chatEffort;
        this.defaultModel = defaultModel == null || defaultModel.isBlank() ? null : defaultModel.trim();
        List<String> tools = new ArrayList<>(parseTools(allowedTools));
        this.skipPermissions = skipPermissions;
        this.sseTimeoutMs = sseTimeoutMs;
        if (mcpInChat && mcpGrants.available()) {
            // Expose SuperAgent's own MCP so the chat agent can create/steer tasks as tools.
            this.mcpGrants = mcpGrants;
            tools.addAll(SUPERAGENT_MCP_TOOLS);
            tools.addAll(McpGrants.WORK_TOOLS);
            tools.addAll(AgentCollabMcpTools.TOOLS);
            tools.addAll(com.superagent.agent.AgentCreateMcpTools.TOOLS);
            tools.addAll(McpGrants.HANDOFF_TOOLS);
            tools.addAll(com.superagent.agent.AgentUpdateMcpTools.TOOLS);
            tools.addAll(McpGrants.SKILL_CHAT_TOOLS);
            tools.addAll(com.superagent.agent.AgentSkillMcpTools.TOOLS);
        } else {
            this.mcpGrants = null;
        }
        this.allowedTools = List.copyOf(tools);
        log.info("ChatService ready: runners={}, workspaceRoot={}, model={}, skipPermissions={}, superagentMcp={}",
                runners.keySet(), workspaceRoot, this.defaultModel, skipPermissions, this.mcpGrants != null);
    }

    private static List<String> parseTools(String csv) {
        if (csv == null || csv.isBlank()) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        for (String t : csv.split("[,\\s]+")) {
            if (!t.isBlank()) {
                out.add(t.trim());
            }
        }
        return List.copyOf(out);
    }


    private com.superagent.core.timing.TurnTimingStore timings; // null in tests: timings aren't kept
    /**
     * session id → hash of the instructions that session was last given. They are sent once per session and again
     * only when they change (an edited character, newly attached skills) or the CLI compacted the conversation:
     * re-sending them on every turn costs tokens and time on messages that are often one line long.
     */
    private final java.util.Map<String, String> injectedPrompts = new java.util.concurrent.ConcurrentHashMap<>();
    /** How hard a chat turn thinks unless the user picked: a greeting shouldn't pay for a long think. */
    private final String chatEffort;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setTimings(com.superagent.core.timing.TurnTimingStore timings) {
        this.timings = timings;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setCredentials(CredentialService credentials) {
        this.credentials = credentials;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setModelRunLeases(ModelRunLeaseService modelRunLeases) {
        this.modelRunLeases = modelRunLeases;
    }

    // Looked up per turn: the customizer (the SuperAgent's) itself depends on this service.
    private org.springframework.beans.factory.ObjectProvider<AgentTurnCustomizer> customizers;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setCustomizers(org.springframework.beans.factory.ObjectProvider<AgentTurnCustomizer> customizers) {
        this.customizers = customizers;
    }

    private com.superagent.platform.connector.ConnectorService connectors; // null in tests: no company connectors
    private com.superagent.core.project.ProjectAccess projects; // null in tests: no projects

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setProjects(com.superagent.core.project.ProjectAccess projects) {
        this.projects = projects;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setConnectors(com.superagent.platform.connector.ConnectorService connectors) {
        this.connectors = connectors;
    }

    // --- session management ---

    public SessionDto createSession(CreateSessionRequest request) {
        String id = UUID.randomUUID().toString();
        AgentType agentType = AgentType.fromString(request == null ? null : request.agentType());
        String title = request != null && request.title() != null && !request.title().isBlank()
                ? request.title().trim() : "New chat";
        String agentId = request != null && request.agentId() != null && !request.agentId().isBlank()
                ? request.agentId().trim() : null;
        String agentOwner = agentId == null ? null : agentStore.find(agentId).map(Agent::owner).orElse(null);
        String workspace = newWorkspace(id, agentOwner, runOn(agentOwner, agentId));
        Instant now = Instant.now();
        ChatSession session = new ChatSession(id, title, agentType, null,
                workspace, agentId, SessionStatus.ACTIVE, now, now);
        store.createSession(session);
        log.info("created session {} ({}, agent={})", id, agentType, agentId);
        return toDto(session);
    }

    /** The sessions of agents the user owns or collaborates on; never anyone else's. */
    public List<SessionDto> listSessions(String user) {
        return store.listSessions().stream()
                .filter(s -> s.status() != SessionStatus.DELETED && canAccess(s, user))
                .map(ChatService::toDto).toList();
    }

    /**
     * Creating a session through the API: only on an agent the caller owns. Attaching one to someone else's
     * agent would make it that agent's current session, so their next turn would land in it.
     */
    public SessionDto createSessionFor(CreateSessionRequest request, String user) {
        String agentId = request == null ? null : request.agentId();
        boolean owns = agentId != null && agentStore.find(agentId)
                .filter(a -> a.status() != AgentStatus.DELETED && user != null && user.equals(a.owner())).isPresent();
        if (!owns) {
            throw new SessionNotFoundException(agentId == null ? "(no agent)" : agentId);
        }
        return createSession(request);
    }

    /**
     * A session that belongs to no agent's conversation (so it never shows in a chat history): the given id,
     * created with its own workspace the first time it's asked for. The id must be a UUID (Claude Code uses it
     * as its conversation id).
     */
    public ChatSession ensureDetachedSession(String id, String title) {
        return store.findSession(id).orElseGet(() -> {
            String workspace = newWorkspace(id, null);
            Instant now = Instant.now();
            ChatSession session = new ChatSession(id, title, AgentType.CLAUDE, null, workspace, null,
                    SessionStatus.ACTIVE, now, now);
            store.createSession(session);
            return session;
        });
    }

    /** The agent's current session — the one its next turn continues — or null if it has none. */
    public String currentSessionId(String agentId) {
        return currentSession(agentId).map(ChatSession::id).orElse(null);
    }

    private Optional<ChatSession> currentSession(String agentId) {
        return store.listSessionsByAgent(agentId).stream()
                .filter(s -> s.status() != SessionStatus.DELETED)
                .max(Comparator.comparing(ChatSession::createdAt));
    }

    /**
     * The session an agent's turn on {@code model} runs in. An agent has many sessions over time: a turn
     * on a different model than the current session's starts a new one (same workspace, so files carry
     * over), and the agent's long-term memory — not the old conversation — is what the new one starts from.
     */
    public ChatSession sessionForTurn(Agent agent, String model) {
        return sessionForTurn(agent, model, false, agent.owner());
    }

    /**
     * {@code modelDown}: the move is because the previous model couldn't run, not because the choice changed.
     * {@code user}: whose turn it is; it runs where they run this agent (v0.4 §7: on their own computer, never on
     * another member's), so a shared conversation moves when the next speaker runs it elsewhere.
     */
    ChatSession sessionForTurn(Agent agent, String model, boolean modelDown, String user) {
        String speaker = user != null ? user : agent.owner();
        String runOn = runOn(speaker, agent.id());
        ChatSession current = currentSession(agent.id()).orElse(null);
        boolean fits = current == null || placement == null || placement.fits(current.workspaceDir(), runOn, speaker);
        if (current == null || memory.modelChanged(agent.id(), model)) {
            boolean switching = current != null;
            String previous = memory.lastModel(agent.id());
            current = startSession(agent, current == null ? null : fits ? current.workspaceDir() : earlierWorkspace(agent, runOn, speaker),
                    model, !switching ? ChatSession.FIRST : modelDown ? ChatSession.MODEL_DOWN : ChatSession.MODEL_CHANGED,
                    speaker, runOn);
            log.info("agent {} starts session {} on model {}", agent.id(), current.id(), model);
            runLog.info(agent, AgentLogService.SESSION, "开新会话 #" + sessionNumber(agent.id(), current.id())
                    + (switching ? "（切换模型：" + modelLabel(previous) + " → " + modelLabel(model) + "）" : "（首次对话）"),
                    switching ? "新会话从 Agent 记忆和最近的对话原文继续" : null);
            if (switching) {
                memory.consolidateSoon(agent);
            }
        } else if (!fits) {
            // Set to run elsewhere (the cloud, or this person's own computer): there, in the workspace it last had
            // there if it had one. Like any new session, it goes on from the agent's memory and recent messages.
            current = startSession(agent, earlierWorkspace(agent, runOn, speaker), model, ChatSession.PLACE, speaker, runOn);
            log.info("agent {} moves to session {} for {}'s turn ({})", agent.id(), current.id(), speaker, runOn);
            runLog.info(agent, AgentLogService.SESSION, "开新会话 #" + sessionNumber(agent.id(), current.id())
                    + (com.superagent.worker.hub.RunLocations.MY_COMPUTER.equals(runOn) ? "（换到 " + displayName(speaker) + " 的电脑上跑）"
                    : "（换到云端跑）"), "新会话从 Agent 记忆和最近的对话原文继续");
        } else if (placement != null && !placement.usable(current.workspaceDir())) {
            // On this server (from before the Workers) or on a Worker that's gone: a new workspace on one that's here.
            // The conversation goes on from the agent's memory and recent messages, as after any new session.
            current = startSession(agent, null, model, ChatSession.MACHINE, speaker, runOn);
            log.info("agent {} moves to session {} on a new workspace: its machine can't take runs", agent.id(), current.id());
            runLog.info(agent, AgentLogService.SESSION, "开新会话 #" + sessionNumber(agent.id(), current.id())
                    + "（原来的执行机器不可用，换到在线的执行机器）", "新会话从 Agent 记忆和最近的对话原文继续");
        }
        if (placement != null && placement.heldByItsOwner(current.workspaceDir())) {
            throw com.superagent.worker.hub.MyComputerOfflineException.inUse(); // nothing new starts while they use it
        }
        // No length rule: a long conversation is compacted by the CLI itself (see the compaction notes in the chat).
        memory.recordModel(agent, model);
        return current;
    }

    /**
     * Gives up on the agent's current session (it kept failing) and moves it to a fresh one in the same
     * workspace. Users never see sessions — the new one picks up from memory and the last few messages.
     */
    public ChatSession rotateSession(Agent agent) {
        String workspace = currentSession(agent.id()).map(ChatSession::workspaceDir).orElse(null);
        ChatSession fresh = startSession(agent, workspace, memory.lastModel(agent.id()), ChatSession.FAILURES);
        log.info("agent {} moved to fresh session {}", agent.id(), fresh.id());
        runLog.warn(agent, AgentLogService.SESSION, "会话连续失败 " + memory.failureLimit() + " 次，已切换到新会话 #"
                + sessionNumber(agent.id(), fresh.id()) + " 并重试", "新会话从 Agent 记忆和最近的对话原文继续；已触发记忆沉淀");
        memory.consolidateSoon(agent);
        return fresh;
    }

    /**
     * The conversation outgrew the model's context and the CLI couldn't compact its way out: no use retrying it, so
     * move to a fresh one at once instead of after the usual run of failures. Only a resumed conversation can overflow.
     */
    private static boolean overflowed(Attempt attempt) {
        return attempt.failed() && attempt.session().agentSessionId() != null
                && com.superagent.runtime.cli.Compaction.overflow(attempt.error());
    }

    private ChatSession rotateForOverflow(Agent agent, String error) {
        String workspace = currentSession(agent.id()).map(ChatSession::workspaceDir).orElse(null);
        ChatSession fresh = startSession(agent, workspace, memory.lastModel(agent.id()), ChatSession.TOO_LONG);
        log.info("agent {}: context overflowed ({}); moved to fresh session {}", agent.id(), error, fresh.id());
        runLog.warn(agent, AgentLogService.SESSION, "上下文超出模型上限且 CLI 没能压缩，已切换到新会话 #"
                + sessionNumber(agent.id(), fresh.id()) + " 并重试", "新会话从 Agent 记忆和最近的对话原文继续；已触发记忆沉淀");
        memory.consolidateSoon(agent);
        return fresh;
    }

    /** 1-based position of a session among the agent's sessions, for the run log (users never see ids). */
    private int sessionNumber(String agentId, String sessionId) {
        List<ChatSession> sessions = store.listSessionsByAgent(agentId).stream()
                .sorted(Comparator.comparing(ChatSession::createdAt)).toList();
        for (int i = 0; i < sessions.size(); i++) {
            if (sessions.get(i).id().equals(sessionId)) {
                return i + 1;
            }
        }
        return sessions.size();
    }

    private static String modelLabel(String model) {
        return model == null || model.isBlank() ? "默认模型" : model;
    }

    /** One line per turn: how it ended, on which model, how long it took, and how a failure was counted. */
    private void logTurn(Agent agent, String model, long startedAt, Attempt attempt, boolean retried, boolean stopped) {
        if (agent == null) {
            return;
        }
        String took = String.format("%.1fs", (System.currentTimeMillis() - startedAt) / 1000.0);
        String where = "模型 " + modelLabel(model) + " · 会话 #" + sessionNumber(agent.id(), attempt.session().id())
                + " · 用时 " + took;
        if (stopped) {
            runLog.info(agent, AgentLogService.TURN, "一轮被用户停止 · " + where, null);
        } else if (!attempt.failed()) {
            runLog.info(agent, AgentLogService.TURN, (retried ? "完成一轮（换新会话重试后成功）· " : "完成一轮 · ") + where,
                    attempt.error() != null ? "过程中出现过错误：" + attempt.error() : null);
        } else if (!memory.countsAgainstSession(attempt.error())) {
            runLog.warn(agent, AgentLogService.TURN, "一轮失败（网络类问题，不计入会话失败）· " + where, attempt.error());
        } else {
            runLog.error(agent, AgentLogService.TURN, "一轮失败（会话问题，连续第 " + memory.failureCount(agent.id())
                    + "/" + memory.failureLimit() + " 次）· " + where, attempt.error());
        }
    }

    private com.superagent.worker.hub.WorkspacePlacement placement;

    /**
     * A new conversation's workspace, on a Worker (no placement, in tests: this server): {@code owner}'s preferred one
     * when it has room (null: no one's). Only a name: the Worker makes it when a run starts there.
     */
    private String newWorkspace(String id, String owner) {
        return newWorkspace(id, owner, com.superagent.worker.hub.RunLocations.CLOUD);
    }

    private String newWorkspace(String id, String owner, String runOn) {
        return placement == null ? TenantPaths.of(workspaceRoot).resolve(id).toString()
                : placement.place("chats", id, null, owner, runOn);
    }

    private com.superagent.worker.hub.RunLocations runLocations;
    private com.superagent.worker.hub.PersonalRuns personalRuns;

    /** Runs on employees' own computers: their own sign-in (absent, in tests: none). */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setPersonalRuns(com.superagent.worker.hub.PersonalRuns personalRuns) {
        this.personalRuns = personalRuns;
    }

    /** Where people run their agents: the cloud, or their own computer (absent, in tests: the cloud). */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setRunLocations(com.superagent.worker.hub.RunLocations runLocations) {
        this.runLocations = runLocations;
    }

    private String runOn(String user, String agentId) {
        return runLocations == null ? com.superagent.worker.hub.RunLocations.CLOUD : runLocations.forAgent(user, agentId);
    }

    /** The newest workspace this agent had where {@code runOn} puts {@code user}'s turns, that can still take runs. */
    private String earlierWorkspace(Agent agent, String runOn, String user) {
        return store.listSessionsByAgent(agent.id()).stream()
                .filter(s -> s.status() != SessionStatus.DELETED && s.workspaceDir() != null)
                .sorted(Comparator.comparing(ChatSession::createdAt).reversed())
                .map(ChatSession::workspaceDir).distinct()
                .filter(ws -> placement.fits(ws, runOn, user) && placement.usable(ws))
                .findFirst().orElse(null);
    }

    /** Where an agent's workspaces go: on a Worker (absent, in tests: this server). */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setPlacement(com.superagent.worker.hub.WorkspacePlacement placement) {
        this.placement = placement;
    }

    private ChatSession startSession(Agent agent, String workspaceDir, String model, String reason) {
        return startSession(agent, workspaceDir, model, reason, agent.owner(), runOn(agent.owner(), agent.id()));
    }

    /** A new workspace on {@code speaker}'s own computer for {@code my_computer}, else in the cloud under the agent's owner. */
    private ChatSession startSession(Agent agent, String workspaceDir, String model, String reason, String speaker,
                                     String runOn) {
        String id = UUID.randomUUID().toString();
        if (workspaceDir == null) { // the agent's first session: its workspace is made now, and later ones share it
            workspaceDir = newWorkspace(id, com.superagent.worker.hub.RunLocations.MY_COMPUTER.equals(runOn) ? speaker
                    : agent.owner(), runOn);
        }
        Instant now = Instant.now();
        ChatSession session = new ChatSession(id, agent.name(), AgentType.CLAUDE, null,
                workspaceDir, agent.id(), SessionStatus.ACTIVE, now, now, model, reason, 0);
        store.createSession(session);
        return session;
    }

    /** The agent's sessions, newest first: the one its next turn continues, then the ones before it. */
    public List<com.superagent.api.chat.AgentSessionDto> agentSessions(String agentId) {
        List<ChatSession> sessions = store.listSessionsByAgent(agentId).stream()
                .filter(s -> s.status() != SessionStatus.DELETED)
                .sorted(Comparator.comparing(ChatSession::createdAt)).toList();
        List<com.superagent.api.chat.AgentSessionDto> out = new ArrayList<>();
        for (int i = sessions.size() - 1; i >= 0; i--) {
            ChatSession s = sessions.get(i);
            int turns = (int) store.listMessages(s.id()).stream().filter(m -> m.role() == MessageRole.ASSISTANT).count();
            out.add(new com.superagent.api.chat.AgentSessionDto(s.id(), i + 1, i == sessions.size() - 1, s.model(),
                    s.reason(), s.cliRestarts(), turns, s.createdAt(), s.updatedAt()));
        }
        return out;
    }

    /** Every session the agent has had, oldest first, each with its messages — the agent's whole conversation. */
    public List<ChatSegmentDto> agentHistory(String agentId) {
        return store.listSessionsByAgent(agentId).stream()
                .filter(s -> s.status() != SessionStatus.DELETED)
                .sorted(Comparator.comparing(ChatSession::createdAt))
                .map(s -> new ChatSegmentDto(s.id(), s.createdAt(),
                        store.listMessages(s.id()).stream().map(m -> toMessageDto(s.id(), m)).toList()))
                .toList();
    }

    public SessionDto renameSession(String sessionId, String title) {
        ChatSession s = store.findSession(sessionId).orElseThrow(() -> new SessionNotFoundException(sessionId));
        String clean = title == null || title.isBlank() ? "Untitled" : title.trim();
        ChatSession renamed = new ChatSession(s.id(), clean, s.agentType(), s.agentSessionId(),
                s.workspaceDir(), s.agentId(), s.status(), s.createdAt(), s.updatedAt(), s.model(), s.reason(), s.cliRestarts());
        store.updateSession(renamed);
        return toDto(renamed);
    }

    /** Soft delete: marks the session DELETED so it drops out of the list; the row is kept. */
    public void deleteSession(String sessionId) {
        ChatSession s = store.findSession(sessionId).orElseThrow(() -> new SessionNotFoundException(sessionId));
        store.updateSession(new ChatSession(s.id(), s.title(), s.agentType(), s.agentSessionId(),
                s.workspaceDir(), s.agentId(), SessionStatus.DELETED, s.createdAt(), Instant.now(), s.model(), s.reason(),
                s.cliRestarts()));
    }

    public SessionDetailDto getSession(String sessionId) {
        ChatSession session = store.findSession(sessionId).orElseThrow(() -> new SessionNotFoundException(sessionId));
        List<MessageDto> messages = store.listMessages(sessionId).stream()
                .map(m -> toMessageDto(sessionId, m)).toList();
        return new SessionDetailDto(toDto(session), messages);
    }

    /**
     * A session that belongs to another user's agent reads as "not found". Sessions with no agent
     * (from before agents) stay open to any signed-in user, as they were.
     */
    public void requireAccess(String sessionId, String user) {
        ChatSession session = store.findSession(sessionId).orElseThrow(() -> new SessionNotFoundException(sessionId));
        // A deleted session, or one of a deleted agent, is gone for everyone: as the agent's own history says.
        if (session.status() == SessionStatus.DELETED || !canAccess(session, user)) {
            throw new SessionNotFoundException(sessionId);
        }
    }

    /**
     * Owner or collaborator of the session's agent. A session with no agent (from before agents existed)
     * belongs to no one, so no one may open it — it used to be open to every signed-in user.
     */
    private boolean canAccess(ChatSession session, String user) {
        if (user == null || session.agentId() == null || session.agentId().isBlank()) {
            return false;
        }
        return canOpenAgent(session.agentId(), user);
    }

    private boolean canOpenAgent(String agentId, String user) {
        return agentStore.find(agentId)
                .filter(a -> a.status() != com.superagent.core.agent.AgentStatus.DELETED)
                .filter(a -> user.equals(a.owner())
                        || members.members(a.id()).stream().anyMatch(m -> m.username().equals(user))
                        || (projects != null && projects.sharesProject(a.id(), user)))
                .isPresent();
    }

    /** The agents the user can open that are answering right now, so the sidebar can mark them while they look elsewhere. */
    public List<String> replyingAgents(String user) {
        if (user == null) {
            return List.of();
        }
        return liveTurns.keySet().stream().filter(id -> canOpenAgent(id, user)).toList();
    }

    // --- sending a message (streamed) ---

    private QuotaService quotas; // null in tests: no limits
    private com.superagent.platform.quota.UserQuotaService userQuotas; // null in tests: no personal limits

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void useUserQuotas(com.superagent.platform.quota.UserQuotaService userQuotas) {
        this.userQuotas = userQuotas;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void useQuotas(QuotaService quotas) {
        this.quotas = quotas;
    }

    public SseEmitter sendMessage(String sessionId, String content) {
        return sendMessage(sessionId, content, List.of(), List.of(), null);
    }

    /** {@code user} is who is chatting: tasks the agent creates through MCP belong to them (null = default owner). */
    /** {@code fileIds}: files the user uploaded for this message (see FileService#upload); they go into the workspace. */
    public SseEmitter sendMessage(String requestedSessionId, String content, List<ImageUploadDto> uploads,
                                  List<String> fileIds, String user) {
        return sendMessage(requestedSessionId, content, uploads, fileIds, user, null);
    }

    /**
     * As above, on {@code pickedModel} when the sender chose one in the composer (null: the default model). It must be
     * a model chats can run on now; another model than the session's starts a new session, from memory and the
     * recent messages, as any change of model does.
     */
    public SseEmitter sendMessage(String requestedSessionId, String content, List<ImageUploadDto> uploads,
                                  List<String> fileIds, String user, String pickedModel) {
        return sendMessage(requestedSessionId, content, uploads, fileIds, user, pickedModel, null);
    }

    /** As above, with how hard the model should think ({@link ReasoningEffort}; null: the CLI's default). */
    public SseEmitter sendMessage(String requestedSessionId, String content, List<ImageUploadDto> uploads,
                                  List<String> fileIds, String user, String pickedModel, String effort) {
        if (pickedModel != null && cliOf(pickedModel).isEmpty()) {
            throw new IllegalArgumentException("模型 " + pickedModel + " 现在不能用于对话（最近一次检查没能调通），请换一个模型");
        }
        return send(requestedSessionId, content, uploads, fileIds, user, pickedModel, effort);
    }

    private SseEmitter send(String requestedSessionId, String content, List<ImageUploadDto> uploads,
                            List<String> fileIds, String user, String pickedModel, String requestedEffort) {
        com.superagent.core.timing.TurnTimer timer = new com.superagent.core.timing.TurnTimer(); // from the request on
        if (quotas != null) {
            quotas.checkTokens();
        }
        if (userQuotas != null) {
            userQuotas.checkCanStart(user); // the sender's own month; a reply already running finishes
        }
        ChatSession session = store.findSession(requestedSessionId)
                .orElseThrow(() -> new SessionNotFoundException(requestedSessionId));
        String sessionId = session.id();
        Agent agent = session.agentId() == null || session.agentId().isBlank() ? null
                : agentStore.find(session.agentId()).orElse(null);
        AgentTurnCustomizer special = agent == null || customizers == null ? null
                : customizers.orderedStream().filter(c -> c.handles(agent)).findFirst().orElse(null);
        if (agent != null && agent.isSuper() && special == null) {
            throw new IllegalStateException("SuperAgent chat is not available");
        }
        if (agent != null && projects != null && projects.archived(agent.id())) {
            throw new IllegalArgumentException("这个 Agent 所在的项目已归档，只能查看，不能再对话");
        }
        // One turn at a time: in a shared agent, another member's turn may be running.
        // Occupy the slot *before* sessionForTurn so the too-long check (which may block up to 90s waiting
        // for a handoff summary) doesn't widen the race window between the busy-check and the reservation.
        String liveKey = agent != null ? agent.id() : sessionId;
        LiveTurn earlyLive = agent != null ? new LiveTurn(user, displayName(user), Instant.now()) : null;
        if (earlyLive != null) {
            LiveTurn existing = liveTurns.putIfAbsent(liveKey, earlyLive);
            if (existing != null) {
                throw new ChatBusyException(existing.byName() + " 触发的回复正在进行中，请稍候");
            }
        } else {
            LiveTurn running = liveTurns.get(liveKey);
            if (running != null) {
                throw new ChatBusyException(running.byName() + " 触发的回复正在进行中，请稍候");
            }
        }
        // #34: mint the turn id before sessionForTurn so a length handoff summary shares this turn with the reply.
        String userMessageId = UUID.randomUUID().toString();
        String model;
        try {
        // Inside the try: no model to run (refused) must release the slot taken above, or the agent stays "replying".
        model = pickedModel != null ? pickedModel : resolveModel(agent, user);
        if (agent != null) {
            // The agent's current session, or a new one if the model changed; never an older one the page still shows.
            session = sessionForTurn(agent, model, false, user);
            sessionId = session.id();
        }
        // The model decides the CLI (a Codex model must run under codex); unknown models keep the session's own.
        AgentType agentType = cliOf(model).orElse(session.agentType());
        if (isOwnComputerModel(model) && (personalRuns == null
                || !personalRuns.ownerOf(session.workspaceDir()).filter(user::equals).isPresent())) {
            throw new IllegalArgumentException("「我的电脑」上的 " + agentType.cliName()
                    + " 只能在你电脑上跑的对话里用：先把这个 Agent 的执行位置设成「我的电脑」，或换一个公司的模型");
        }
        AgentRunner runner = runners.get(agentType);
        if (runner == null) {
            throw new IllegalStateException("No runner for agent type " + agentType);
        }
        String turnEffort = ReasoningEffort.check(agentType.cliName(), requestedEffort);
        // Character first, then its project's shared context (every turn, so a resumed session sees it current),
        // then the index of the agent's skills (their full text is read on demand).
        String basePrompt;
        if (special != null) {
            basePrompt = special.systemPrompt(agent);
        } else {
            String skillIndex = skills.index(agent == null ? List.of() : skills.forAgent(agent.id(), agent.owner()), mcpGrants != null);
            String requirementsNow = agent == null || requirementOverview == null ? null
                    : requirementOverview.forAgent(agent.id(), user).orElse(null);
            basePrompt = joinPrompt(joinPrompt(joinPrompt(joinPrompt(characterAndProject(agent, projects), requirementsNow), skillIndex),
                            toolRules(mcpGrants != null)),
                    worksInTasks(agent) ? ChatTaskResults.guide(taskKinds) : null);
        }

        // The style guide follows this message (a technical question gets the technical one), so it rides on the
        // turn's prompt: in the system prompt it made the "instructions" change on every such message, and they were
        // sent again (and the CLI's context grew by another copy of them).
        final String systemPrompt = basePrompt;
        final String styleForTurn = styleGuidePrompt(agent, content);

        // Images are stored under the user message's id before it's appended, so a bad upload stores nothing.
        List<ImageAttachment> attached = new ArrayList<>(images.save(sessionId, userMessageId, uploads));
        FileService.Delivered delivered = fileIds == null || fileIds.isEmpty() ? null
                : FileService.deliver(files.attach(fileIds, user, sessionId, userMessageId));
        if (delivered != null) {
            attached.addAll(delivered.images());
        }
        String text = content == null ? "" : content;
        store.appendMessage(new ChatMessage(userMessageId, sessionId, MessageRole.USER, text, Instant.now(), user));
        if (agent != null) {
            files.saveLinks(user, agent.id(), null, sessionId, userMessageId, text); // links are resources too
        }
        String prompt = text.isBlank() && !attached.isEmpty() ? ImageAttachmentStore.IMAGE_ONLY_PROMPT : text;
        if (delivered != null) {
            prompt = (text.isBlank() && attached.isEmpty() ? "" : prompt + "\n\n") + delivered.note();
        }
        if (styleForTurn != null && !styleForTurn.isBlank()) {
            prompt = styleForTurn.strip() + "\n\n" + prompt;
        }
        // In a shared agent the model must know who is asking, so it can tell the members' requests apart.
        if (agent != null && !members.members(agent.id()).isEmpty()) {
            prompt = "[" + displayName(user) + "]：" + prompt;
        }

        SseEmitter emitter = new SseEmitter(sseTimeoutMs);
        String assistantMessageId = UUID.randomUUID().toString();
        Cancellation cancellation = new Cancellation();
        if (shuttingDown) {
            liveTurns.remove(liveKey, earlyLive); // release the early reservation
            throw new ChatBusyException("服务正在重启，请稍后再发送");
        }
        // Upgrade the early placeholder (no-agent sessions didn't reserve yet).
        LiveTurn live;
        if (earlyLive != null) {
            live = earlyLive;
            live.sender(emitter);
        } else {
            live = new LiveTurn(user, displayName(user), Instant.now());
            live.sender(emitter);
            if (liveTurns.putIfAbsent(liveKey, live) != null) {
                throw new ChatBusyException("另一条消息刚刚触发了回复，请稍候");
            }
        }
        activeRuns.put(sessionId, cancellation);

        ChatSession turn = session;
        // A session's first turn starts from memory plus the latest messages; later turns resume their history
        // (the memory alone still rides along, for when the CLI has to start over on its own).
        String agentMemory = agent == null ? null
                : session.agentSessionId() == null ? memory.context(agent, Set.of(userMessageId), user) : memory.read(agent);
        String turnPrompt = prompt;
        executor.execute(TenantContext.wrap(() -> {
            try {
                // A person waits for this reply: on full Workers, a minute at most, then they're told they're busy.
                com.superagent.core.process.RunQueue.within(com.superagent.core.process.RunQueue.CHAT, () ->
                        runTurn(agent, turn, agentType, runner, model, systemPrompt, agentMemory, turnPrompt, attached,
                                user, userMessageId, assistantMessageId, new TurnStream(emitter, live, agent, special, timer, turnEffort), cancellation));
            } finally {
                liveTurns.remove(liveKey, live);
                live.end();
            }
        }));
        return emitter;
        } catch (RuntimeException | Error e) {
            // sessionForTurn or other setup threw: release the early reservation so the next message isn't blocked
            liveTurns.remove(liveKey, earlyLive);
            throw e;
        }
    }

    /** How to use the platform tools, for a chat that has them: hand results over as files, settle what's learnt. */
    static String toolRules(boolean withTools) {
        return withTools ? McpGrants.FILES_HINT + "\n\n" + McpGrants.SETTLE_HINT + "\n\n" + McpGrants.WORK_HINT : null;
    }

    private com.superagent.core.requirement.RequirementOverview requirementOverview; // null in tests: none

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setRequirementOverview(com.superagent.core.requirement.RequirementOverview requirementOverview) {
        this.requirementOverview = requirementOverview;
    }

    /** Who the agent is, then the shared context of its project (none outside a project). */
    static String characterAndProject(Agent agent, com.superagent.core.project.ProjectAccess projects) {
        if (agent == null) {
            return null;
        }
        String project = projects == null ? null : projects.context(agent.id(), null).orElse(null);
        return joinPrompt(AgentCharacters.systemPrompt(agent), project);
    }

    private com.superagent.core.writing.StyleGuideSource styleGuide; // null in tests: no document standard

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setStyleGuide(com.superagent.core.writing.StyleGuideSource styleGuide) {
        this.styleGuide = styleGuide;
    }

    /** The company's document standard, in every conversation (not only where an agent has the skill). */
    String styleGuidePrompt(Agent agent, String message) {
        return styleGuide(styleGuide, agent == null ? "" : agent.name() + " " + (agent.persona() == null ? "" : agent.persona()), message);
    }

    static String styleGuide(com.superagent.core.writing.StyleGuideSource source, String agentText, String message) {
        if (source == null) {
            return null;
        }
        boolean technical = com.superagent.core.writing.StyleGuideSource.looksTechnical(agentText + " " + (message == null ? "" : message));
        return source.compactGuide(technical).orElse(null);
    }

    private static String joinPrompt(String a, String b) {
        return a == null ? b : b == null ? a : a + "\n\n" + b;
    }

    /** Model precedence: the agent's own override > admin's system default > deployment config. */
    /** An agent with the task tools does its work in tasks: talk here, work there. */
    private boolean worksInTasks(Agent agent) {
        return agent != null && !agent.isSuper() && mcpGrants != null && taskResults != null;
    }

    /**
     * Every conversation runs on the admin's default model, not on a model of its own: the chat thinks and hands out
     * work, which wants the strongest; the work itself runs in tasks, each on a model chosen for it.
     */
    /** The CLI a model runs under: a company model's, or {@code local:<cli>}'s own; empty: none that runs here. */
    private Optional<AgentType> cliOf(String model) {
        Optional<String> cli = isOwnComputerModel(model)
                ? Optional.of(com.superagent.api.provider.ChatModelsDto.localCli(model))
                : providerService.cliFor(model);
        return cli.map(AgentType::fromString).filter(runners::containsKey);
    }

    private static boolean isOwnComputerModel(String model) {
        return model != null && model.startsWith(com.superagent.api.provider.ChatModelsDto.LOCAL_PREFIX);
    }

    /**
     * What {@code user} may also pick for a chat that runs on their own computer: each CLI there that runs here, on its
     * own sign-in and default model (v0.4 §7), whether or not the company has a key for it; then each model its account
     * there lists, for a CLI that can list them.
     */
    public List<com.superagent.api.provider.ChatModelsDto.Model> ownComputerModels(String user) {
        if (placement == null) {
            return List.of();
        }
        List<com.superagent.api.provider.ChatModelsDto.Model> all = new ArrayList<>();
        placement.runnersOnTheirComputer(user).stream()
                .filter(cli -> runners.containsKey(AgentType.fromString(cli))
                        && runners.get(AgentType.fromString(cli)).runsOnOwnSignIn())
                .forEach(cli -> {
                    String id = com.superagent.api.provider.ChatModelsDto.LOCAL_PREFIX + cli;
                    all.add(ownComputerModel(id, cli));
                    placement.modelsOnTheirComputer(user, cli).forEach(m -> all.add(ownComputerModel(id + "/" + m, cli)));
                });
        return List.copyOf(all);
    }

    private static com.superagent.api.provider.ChatModelsDto.Model ownComputerModel(String id, String cli) {
        return new com.superagent.api.provider.ChatModelsDto.Model(id, cli, "local",
                com.superagent.api.provider.ChatModelsDto.OWN_COMPUTER, null, null, List.of());
    }

    /** Display / tests without a payer: same as {@link #resolveModel(Agent, String)} with no user filter. */
    public String resolveModel(Agent agent) {
        return resolveModel(agent, null);
    }

    /**
     * Picks a model this payer can actually run: a company-authenticated CLI; a managed CLI additionally needs the
     * company's own API key (the gateway never falls back to the machine's login).
     */
    public String resolveModel(Agent agent, String payerUserId) {
        if (modelRouter != null) {
            List<String> company = modelRouter.chatModels();
            List<String> usable = company.stream().filter(this::authenticatable).toList();
            if (!usable.isEmpty()) {
                return usable.get(0);
            }
            if (!company.isEmpty()) {
                throw new ForbiddenException(
                        "可用的受管模型需要本公司配置对应 CLI 的 API Key：请管理员在「模型」里添加");
            }
            throw new ForbiddenException(
                    "本公司还没有可用的大模型：请管理员在「模型」里为至少一个 CLI 配置 API Key，并确认默认/备份模型可用");
        }
        String model = settingsService.agentDefaultModel();
        return model != null ? model : defaultModel;
    }

    /** Unmanaged + company-auth → OK. Managed → the company's own API key (not the machine login) is required. */
    private boolean authenticatable(String model) {
        String cli = providerService.cliFor(model).orElse(null);
        if (cli == null || !providerService.canAuthenticate(cli)) {
            return false;
        }
        if (modelRunLeases == null || !modelRunLeases.managed(cli)) {
            return true;
        }
        return credentials == null || credentials.hasOwnKey(cli);
    }

    /**
     * Stops the in-flight turn for a session, if any — or for its agent's current session, since a model
     * change moves the turn into a new session the page doesn't know about yet.
     */
    public void stopGeneration(String sessionId) {
        Optional.ofNullable(activeRuns.get(sessionId)).ifPresent(Cancellation::cancel);
        store.findSession(sessionId).map(ChatSession::agentId).filter(a -> !a.isBlank())
                .map(this::currentSessionId).map(activeRuns::get).ifPresent(Cancellation::cancel);
    }

    /**
     * Edits one of the user's own messages in place (record only; does not re-run the agent). What the model wrote is
     * the record of what it said, and isn't edited by anyone.
     */
    public void editMessage(String sessionId, String messageId, String content) {
        store.findSession(sessionId).orElseThrow(() -> new SessionNotFoundException(sessionId));
        ChatMessage m = store.listMessages(sessionId).stream().filter(x -> x.id().equals(messageId)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("No such message: " + messageId));
        if (m.role() != MessageRole.USER) {
            throw new IllegalArgumentException("模型输出的内容不能编辑");
        }
        store.updateMessage(sessionId, messageId, content);
    }

    /**
     * Starts the line a failed turn's error is kept under in its reply, so reopening the chat still says what went
     * wrong instead of showing an empty reply. The page styles what follows it as an error.
     */
    public static final String ERROR_MARK = "⚠️ 出错了：";

    /**
     * Ends a reply that stopped before it finished: the user stopped it, or the server went down mid-turn. The page
     * shows it as a note under the reply; it reads as plain words where the history is carried into a new session.
     */
    public static final String STOPPED_MARK = "⏸ 回复被中断";

    /** Said when a reply hits the company's tool-call cap: why it stopped, and the two ways on. */
    static String toolCapNote(int calls) {
        return "\n\n⚠️ 这一轮已经调用了 " + calls + " 次工具，先停在这里：每次调用都要把整段对话重读一遍，"
                + "继续在对话里做会很费 token。这件事更适合建成任务来做——回复「建成任务」我来整理任务参数；"
                + "也可以回复「继续」接着做。";
    }

    /** The reply as stored: what was said, then the error if the turn failed, or that it was stopped. */
    static String storedReply(String text, String error, boolean cancelled) {
        String said = text == null ? "" : text;
        if (cancelled) {
            return (said.isBlank() ? "" : said.stripTrailing() + "\n\n") + STOPPED_MARK;
        }
        if (error == null || error.isBlank()) {
            return said;
        }
        return (said.isBlank() ? "" : said.stripTrailing() + "\n\n") + ERROR_MARK + error.strip();
    }

    /** How one attempt at a turn went. {@code error} set + blank {@code text} = the attempt failed. */
    /** How many other models a turn tries when its model can't run. */
    private static final int MODEL_HOPS = 2;

    private record Attempt(ChatSession session, String text, String error, String agentSessionId) {
        boolean failed() {
            return text.isBlank() && error != null;
        }
    }

    /**
     * Runs a turn. If it fails and that tips the session over its failure limit (network trouble never
     * counts), the agent moves to a fresh session — memory plus the last messages — and the same message is
     * tried once more there. All of it is invisible to the user, who only ever talks to the agent: errors are
     * held back until it's clear the turn really failed.
     */
    private void runTurn(Agent agent, ChatSession session, AgentType agentType, AgentRunner runner, String model,
                         String systemPrompt, String agentMemory, String prompt, List<ImageAttachment> attached,
                         String user, String userMessageId, String assistantMessageId, TurnStream emitter,
                         Cancellation cancellation) {
        long startedAt = System.currentTimeMillis();
        boolean retried = false;
        boolean saved = false;
        try {
            Attempt attempt = attempt(session, agentType, runner, model, systemPrompt, agentMemory, prompt, attached,
                    user, userMessageId, assistantMessageId, emitter, cancellation);
            // The model itself can't run (endpoint, every key, quota, gone): the same turn again on the next model the
            // conversation may use, quietly. The failed one is passed over for a while, then tried again.
            for (int hop = 0; hop < MODEL_HOPS && agent != null && modelRouter != null && !isOwnComputerModel(model)
                    && attempt.failed()
                    && !cancellation.isCancelled() && EndpointFailures.isModelFailure(attempt.error()); hop++) {
                modelRouter.reportFailure(model, attempt.error());
                String failed = model;
                String next = modelRouter.chatModels().stream().filter(m -> !m.equals(failed)).findFirst().orElse(null);
                AgentType nextType = next == null ? null : providerService.cliFor(next).map(AgentType::fromString)
                        .filter(runners::containsKey).orElse(null);
                if (nextType == null) {
                    break;
                }
                log.warn("agent {}: {} can't run ({}); this turn moves to {}", agent.id(), model, attempt.error(), next);
                model = next;
                agentType = nextType;
                runner = runners.get(nextType);
                // Keep the same turnId (userMessageId); attempt() issues a fresh run token for the new CLI.
                ChatSession moved = sessionForTurn(agent, next, true, user);
                attempt = attempt(moved, agentType, runner, model, systemPrompt, memory.context(agent, Set.of(userMessageId), user),
                        prompt, attached, user, userMessageId, assistantMessageId, emitter, cancellation);
            }
            if (agent != null && !cancellation.isCancelled()) {
                if (!attempt.failed()) {
                    memory.recordSuccess(agent);
                } else if (overflowed(attempt) || memory.recordFailure(agent, attempt.error())) {
                    retried = true;
                    ChatSession fresh = overflowed(attempt) ? rotateForOverflow(agent, attempt.error()) : rotateSession(agent);
                    attempt = attempt(fresh, agentType, runner, model, systemPrompt,
                            memory.context(agent, Set.of(userMessageId), user), prompt, attached, user, userMessageId,
                            assistantMessageId, emitter, cancellation);
                    if (attempt.failed()) {
                        memory.recordFailure(agent, attempt.error());
                    } else {
                        memory.recordSuccess(agent);
                    }
                }
            }
            store.appendMessage(new ChatMessage(assistantMessageId, attempt.session().id(),
                    MessageRole.ASSISTANT, storedReply(attempt.text(), attempt.error(), cancellation.isCancelled()), Instant.now()));
            saved = true;
            saveTiming(emitter, attempt.session().id(), assistantMessageId); // before "done": the page reloads then
            persistSessionUpdate(attempt.session(), agentType, attempt.agentSessionId(), prompt);
            logTurn(agent, model, startedAt, attempt, retried, cancellation.isCancelled());

            if (emitter.live().interrupted()) {
                return; // shutdown already ended this reply's streams
            }
            if (attempt.error() != null && !cancellation.isCancelled()) {
                send(emitter, new StreamEventDto("error", -1, attempt.error()));
            }
            if (cancellation.isCancelled()) {
                send(emitter, new StreamEventDto("stopped", -1, attempt.text()));
            }
            send(emitter, new StreamEventDto("done", -1, attempt.text()));
            emitter.sender().complete();
        } catch (Exception e) {
            log.error("turn failed for session {}", session.id(), e);
            String detail = e.getMessage() != null ? e.getMessage() : "agent run failed";
            if (!saved) { // keep the error in the conversation, or reopening it shows nothing went wrong
                store.appendMessage(new ChatMessage(assistantMessageId, session.id(), MessageRole.ASSISTANT,
                        storedReply("", detail, false), Instant.now()));
                saveTiming(emitter, session.id(), assistantMessageId);
            }
            if (!emitter.live().interrupted()) {
                send(emitter, new StreamEventDto("error", -1, detail));
                emitter.sender().complete();
            }
        } finally {
            activeRuns.remove(session.id(), cancellation);
            synchronized (activeRuns) {
                activeRuns.notifyAll();
            }
        }
    }

    /** One run of the turn in {@code session}: output streams live, errors are only collected. */
    private Attempt attempt(ChatSession session, AgentType agentType, AgentRunner runner, String model,
                            String systemPrompt, String agentMemory, String prompt, List<ImageAttachment> attached,
                            String user, String userMessageId, String assistantMessageId, TurnStream emitter,
                            Cancellation cancellation) {
        StringBuilder textAccumulator = new StringBuilder();
        AtomicReference<String> resultText = new AtomicReference<>();
        AtomicReference<String> error = new AtomicReference<>();
        java.util.concurrent.atomic.AtomicBoolean compactionSeen = new java.util.concurrent.atomic.AtomicBoolean();
        String agentSessionId = agentSessionIdFor(session, agentType);
        // The context the conversation's last turn read: if this one reads far less, the CLI compacted it.
        com.superagent.core.usage.UsageRecord lastTurn = agentSessionId == null || usageStore == null ? null
                : usageStore.latestChatTurn(session.id());
        AtomicReference<String> capturedAgentSessionId = new AtomicReference<>(agentSessionId);
        // Every tool call re-reads the whole conversation: past the company's cap the reply stops and suggests a task.
        int maxToolCalls = settingsService == null ? 0 : settingsService.chatTurnMaxToolCalls();
        java.util.concurrent.atomic.AtomicInteger toolCalls = new java.util.concurrent.atomic.AtomicInteger();

        String cli = agentType.cliName();
        // On an employee's own computer: their own sign-in, and their usage (v0.4 §7): no company Key is looked for, the
        // company needn't have one for that CLI at all.
        java.util.Optional<String> computerOf = personalRuns == null ? java.util.Optional.empty()
                : personalRuns.ownerOf(session.workspaceDir());
        String notHere = computerOf.isPresent() ? com.superagent.worker.hub.PersonalRuns.refusal(runner) : null;
        if (notHere != null) {
            throw new IllegalArgumentException(notHere);
        }
        CredentialService.Choice choice = credentials == null || computerOf.isPresent() ? new CredentialService.Choice(null)
                : credentials.current(cli);
        boolean managed = computerOf.isEmpty() && modelRunLeases != null && modelRunLeases.managed(cli);
        // Managed: ensure the company has a Key (gateway will decrypt it), but inject only a run token into the CLI.
        // Issue the lease before UsageContext so CLI TOKENS share the same runId as gateway settlements.
        ModelRunLease lease = null;
        RunCredential runCredential = choice.credential();
        String managedRunId = null;
        if (managed) {
            if (choice.credential() == null || choice.credential().apiKey() == null || choice.credential().apiKey().isBlank()) {
                throw new ForbiddenException("本公司还没有配置 " + cli + " 的 API Key：受管网关不能使用机器上的登录态");
            }
            managedRunId = java.util.UUID.randomUUID().toString();
            // turnId = userMessageId (#34): tools / hops / retries keep this; a new user message starts a new turn.
            lease = modelRunLeases.issue(userMessageId, managedRunId, user, cli, model, java.time.Duration.ofHours(2));
            runCredential = new RunCredential(lease.runId(), lease.gatewayBaseUrl(), lease.token(), true);
        }

        // The tokens go on whoever sent the message (in a shared agent, that member), not the agent's owner.
        // sessionId stays the chat session (tooLong / latestChatTurn); runId is only for gateway shadowing.
        com.superagent.core.usage.UsageContext forCompany = new com.superagent.core.usage.UsageContext(user,
                emitter.agent() != null && emitter.agent().isSuper() ? com.superagent.core.usage.UsageContext.SOURCE_SUPERAGENT
                        : com.superagent.core.usage.UsageContext.SOURCE_CHAT,
                session.agentId(), null, session.id(), cli, assistantMessageId, null, managedRunId);
        com.superagent.core.usage.UsageContext paying = computerOf.isPresent() ? forCompany.onLocalAccount() : forCompany;
        if (computerOf.isPresent()) {
            if (emitter.agent() != null) {
                runLog.info(emitter.agent(), AgentLogService.TURN,
                        personalRuns.note(computerOf.get()), null);
            }
        }
        // Whatever the run prints is shown and kept for everyone on the conversation: mask secrets first.
        com.superagent.core.security.SecretRedactor redactor = new com.superagent.core.security.SecretRedactor();
        AgentEventSink sink = emitter.timer().tapTools(com.superagent.core.usage.UsageRecorder.tap(usage, paying, redactor.wrap(event -> {
            store.appendEvent(new AgentEvent(session.id(), assistantMessageId, event.seq(),
                    event.type(), event.payload(), event.createdAt()));
            switch (event.type()) {
                case ERROR -> error.set(event.payload()); // held back: this attempt may yet be retried
                case TEXT -> textAccumulator.append(event.payload());
                case RESULT -> resultText.set(event.payload());
                case COMPACTED -> compactionSeen.set(true);
                case SYSTEM -> {
                    if (event.payload() != null && !event.payload().isBlank()) {
                        capturedAgentSessionId.set(event.payload());
                    }
                }
                default -> { /* thinking / tool use: forwarded below */ }
            }
            if (event.type() != AgentEventType.ERROR) {
                send(emitter, new StreamEventDto(event.type().name().toLowerCase(), event.seq(), event.payload()));
            }
            if (event.type() == AgentEventType.TOOL_USE && maxToolCalls > 0 && toolCalls.incrementAndGet() == maxToolCalls
                    && !cancellation.isCancelled()) {
                String note = toolCapNote(maxToolCalls);
                textAccumulator.append(note);
                send(emitter, new StreamEventDto("text", event.seq(), note));
                log.info("session {}: reply stopped after {} tool calls", session.id(), maxToolCalls);
                cancellation.cancel();
            }
        })));

        AgentTurnCustomizer special = emitter.special();
        // A SuperAgent's chat carries only the tools this message calls for; other agents keep theirs (their work
        // depends on them, and they are not the ones people find slow).
        java.util.Set<String> turnTools = special == null ? null : toolsForTurn(session.id(), prompt);
        McpGrants.Grant grant = special != null
                ? special.openGrant(emitter.agent(), user, session, assistantMessageId, turnTools)
                : mcpGrants == null ? null
                        : mcpGrants.openChat(user, session.agentId(), session.id(), assistantMessageId, session.workspaceDir(), turnTools);
        redactor.add(choice.credential());
        // The company's connectors, with the identity of whoever sent this message (their own authorizations).
        List<McpServerSpec> connected = connectors == null ? List.of() : connectors.mcpServersFor(user);
        List<String> tools = allowedTools;
        if (special != null) {
            // The built-in tools only: the chat MCP tools belong to a CHAT grant, not this agent's own.
            boolean shell = special.runsCommands(emitter.agent());
            tools = new ArrayList<>(allowedTools.stream().filter(t -> !t.startsWith("mcp__") && (shell || !t.equals("Bash"))).toList());
            tools.addAll(special.tools(emitter.agent()));
        }
        if (!connected.isEmpty()) {
            tools = new ArrayList<>(tools);
            tools.addAll(com.superagent.platform.connector.ConnectorService.toolPatterns(connected));
        }
        String sent = special != null ? special.prompt(emitter.agent(), session, prompt)
                : worksInTasks(emitter.agent()) ? taskResults.prompt(session.id(), prompt, emitter.agent().id(), user) : prompt;
        if (special != null && turnTools != null) {
            sent = sent + "\n\n（文档、自动化、工作类型这些工具要在用户明确提到时才会带上；需要就请他说要做哪件事。）";
        }
        String promptHash = systemPrompt == null ? null : hashOf(systemPrompt);
        boolean injectPrompt = systemPrompt != null && !promptHash.equals(injectedPrompts.get(session.id()));
        // local:<cli> runs the CLI's own default model, local:<cli>/<model> that model of its account (the CLI gets it).
        String runModel = isOwnComputerModel(model) ? com.superagent.api.provider.ChatModelsDto.localModel(model) : model;
        AgentRunRequest request = new AgentRunRequest(session.id(), agentSessionId, session.workspaceDir(), sent, runModel,
                tools, skipPermissions && (special == null || special.runsCommands(emitter.agent())), McpGrants.withServers(grant == null ? null : mcpGrants.mcpConfig(grant), connected),
                injectPrompt ? systemPrompt : null, attached, agentMemory, runCredential,
                // Only where this attempt's CLI takes it (a model that couldn't run may have moved the turn to another).
                ReasoningEffort.accepts(agentType.cliName(), effortFor(agentType.cliName(), emitter.effort())) ? effortFor(agentType.cliName(), emitter.effort()) : null);
        try {
            runOnce(runner, request, sink, cancellation, error, session, emitter.timer());
            // The endpoint or key failed (auth, quota, server down) before anything was said: switch to the
            // next key in the pool and try the same turn once more, so the user rarely sees the failure.
            // Managed runs rotate Keys inside the gateway — do not put the next company Key into the CLI.
            boolean nothingSaid = textAccumulator.isEmpty() && resultText.get() == null;
            if (!managed && computerOf.isEmpty() && credentials != null && nothingSaid && error.get() != null
                    && !cancellation.isCancelled()) {
                Optional<CredentialService.Choice> next = credentials.failover(cli, choice, error.get());
                if (next.isPresent()) {
                    redactor.add(next.get().credential());
                    log.info("session {}: retrying the turn on endpoint {}", session.id(), next.get().id());
                    error.set(null);
                    runOnce(runner, request.withCredential(next.get().credential()), sink, cancellation, error, session,
                            emitter.timer());
                }
            }
        } finally {
            if (lease != null) {
                modelRunLeases.revoke(lease.token());
            }
            if (grant != null) {
                mcpGrants.close(grant);
            }
        }
        boolean compacted = compactionSeen.get();
        if (!compacted && lastTurn != null && error.get() == null) {
            compacted = noteInferredCompaction(session, assistantMessageId, lastTurn, emitter);
        }
        if (compacted) {
            injectedPrompts.remove(session.id()); // they went with the compacted context: sent again next turn
        } else if (injectPrompt && error.get() == null) {
            injectedPrompts.put(session.id(), promptHash);
        }
        log.info("session {}: instructions {} chars ({}), turn {} chars{}", session.id(),
                systemPrompt == null ? 0 : systemPrompt.length(), injectPrompt ? "sent" : "kept", sent.length(),
                compacted ? ", compacted" : "");
        String text = resultText.get() != null ? resultText.get() : textAccumulator.toString();
        return new Attempt(session, text == null ? "" : text, error.get(), capturedAgentSessionId.get());
    }

    /** A CLI that doesn't report its compactions: tell one from the context shrinking between two turns. */
    private boolean noteInferredCompaction(ChatSession session, String messageId, com.superagent.core.usage.UsageRecord lastTurn,
                                        TurnStream emitter) {
        com.superagent.core.usage.UsageRecord now = usageStore.latestChatTurn(session.id());
        if (now == null || now.id().equals(lastTurn.id())
                || !com.superagent.runtime.cli.Compaction.inferred(lastTurn.contextTokens(), now.contextTokens())) {
            return false;
        }
        String payload = com.superagent.runtime.cli.Compaction.payload("inferred", lastTurn.contextTokens(), now.contextTokens());
        store.appendEvent(new AgentEvent(session.id(), messageId, Long.MAX_VALUE, AgentEventType.COMPACTED, payload, Instant.now()));
        send(emitter, new StreamEventDto("compacted", -1, payload));
        return true;
    }

    /**
     * The tools this turn gets: the task ones always (an agent is there to get work done), the others only when the
     * message is about them — a greeting shouldn't carry sixty tool definitions. Groups stay on for a few turns so a
     * follow-up ("go ahead then") still has what the last message brought in.
     */
    java.util.Set<String> toolsForTurn(String sessionId, String prompt) {
        String text = prompt == null ? "" : prompt;
        java.util.Set<String> out = new java.util.LinkedHashSet<>(CORE_TOOLS);
        int turn = sessionTurns.merge(sessionId, 1, Integer::sum);
        java.util.Map<String, Integer> used = sessionGroups.computeIfAbsent(sessionId, k -> new java.util.concurrent.ConcurrentHashMap<>());
        used.entrySet().removeIf(e -> turn - e.getValue() > GROUPS_LAST_TURNS);
        for (var group : TOOL_GROUPS.entrySet()) {
            if (group.getValue().stream().anyMatch(text::contains)) {
                out.addAll(group.getKey());
                used.put(String.join(" ", group.getKey()), turn);
            }
        }
        for (String names : used.keySet()) {
            out.addAll(java.util.Arrays.asList(names.split(" ")));
        }
        return out;
    }

    /**
     * The tools every chat turn has: everything the agent does as part of its normal work — tasks, files, skills,
     * requirements, the inbox, colleagues — plus the time. They cost a few thousand tokens together, and leaving one
     * out (requirements were) makes the agent answer "I can't see that" about work it is meant to do.
     */
    static final java.util.Set<String> CORE_TOOLS = java.util.Set.of(
            "start_task", "propose_plan", "list_tasks", "get_task", "reply_task", "assign_task", "list_assigned_tasks",
            "list_team", "get_current_time",
            "file_", "skill_", "list_skills", "requirement_", "inbox_", "todo_",
            "collab_", "hire_member", "update_member", "place_member");

    /**
     * The rare, heavy groups: brought in when the message is about them. Documents (~4k tokens) and work types
     * (~2k) are the bulk of what is left out, and a chat rarely needs them without saying so.
     */
    static final java.util.Map<java.util.List<String>, java.util.List<String>> TOOL_GROUPS = java.util.Map.of(
            java.util.List.of("create_automation", "list_automations", "get_automation", "update_automation",
                    "set_automation_enabled", "run_automation_now", "delete_automation"),
            java.util.List.of("自动化", "定时", "每天", "每周", "每月"),
            java.util.List.of("feishu_doc_", "dingtalk_doc_"), java.util.List.of("飞书文档", "钉钉文档", "文档"),
            java.util.List.of("worktype_"), java.util.List.of("工作类型", "文体"));

    private static final int GROUPS_LAST_TURNS = 3;
    private final java.util.Map<String, Integer> sessionTurns = new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.Map<String, java.util.Map<String, Integer>> sessionGroups = new java.util.concurrent.ConcurrentHashMap<>();

    /** What the user picked for this turn, else the chat default (low unless configured otherwise). */
    private String effortFor(String cli, String asked) {
        if (asked != null && !asked.isBlank()) {
            return asked;
        }
        return chatEffort == null || chatEffort.isBlank() ? null : chatEffort;
    }

    /** A short, stable hash: what tells a changed instruction set from the same one sent before. */
    private static String hashOf(String text) {
        try {
            return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                    .digest(text.getBytes(java.nio.charset.StandardCharsets.UTF_8)), 0, 8);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private void runOnce(AgentRunner runner, AgentRunRequest request, AgentEventSink sink, Cancellation cancellation,
                         AtomicReference<String> error, ChatSession session, com.superagent.core.timing.TurnTimer timer) {
        timer.attemptStarted();
        try {
            // Every attempt, a retry on another Key included: none of the company's goes to an employee's computer.
            runner.runChat(personalRuns == null ? request : personalRuns.onTheirAccount(request), sink, cancellation);
        } catch (RuntimeException e) {
            // A runner that blows up is a failed attempt like any other: it may count against the session.
            log.warn("turn attempt failed in session {}", session.id(), e); // unexpected: keep where it came from
            error.set(e.getMessage() != null ? e.getMessage() : "agent run failed");
        } finally {
            timer.attemptEnded();
        }
    }

    /** Keeps where the reply's time went, shown under it; losing it must never cost the reply. */
    private void saveTiming(TurnStream stream, String sessionId, String messageId) {
        if (timings == null) {
            return;
        }
        try {
            timings.save(stream.timer().finish(sessionId, messageId, null));
        } catch (RuntimeException e) {
            log.warn("could not keep the timing of reply {}: {}", messageId, e.getMessage());
        }
    }

    /** The compactions the CLI made in these sessions, each on the reply during which it happened. */
    public List<AgentEvent> compactions(java.util.Collection<String> sessionIds) {
        return sessionIds.stream().flatMap(id -> store.listEvents(id, AgentEventType.COMPACTED).stream()).toList();
    }

    /** The timings of these sessions' replies, for showing under them. */
    public List<com.superagent.core.timing.TurnTiming> timings(java.util.Collection<String> sessionIds) {
        return timings == null ? List.of() : timings.forSessions(sessionIds);
    }

    /**
     * The stored agent session id belongs to whichever CLI ran last ({@code session.agentType()}). After a
     * model switch to the other CLI, hand it an id it understands instead: Claude's conversation id is the
     * SuperAgent session id (its first turn passes {@code --session-id}; a missing one falls back to a fresh
     * conversation), and Codex finds its own thread from the session id on disk.
     */
    private static String agentSessionIdFor(ChatSession session, AgentType agentType) {
        if (agentType == session.agentType() || session.agentSessionId() == null) {
            return session.agentSessionId();
        }
        return session.id();
    }

    private void persistSessionUpdate(ChatSession session, AgentType agentType, String agentSessionId,
                                      String firstPrompt) {
        ChatSession updated = session;
        if (agentType != session.agentType()) {
            updated = session.withAgentType(agentType, agentSessionId);
        } else if (agentSessionId != null && !agentSessionId.equals(session.agentSessionId())) {
            updated = updated.withAgentSessionId(agentSessionId);
        }
        if ("New chat".equals(session.title())) {
            updated = updated.withTitle(deriveTitle(firstPrompt));
        } else {
            updated = updated.touched();
        }
        store.updateSession(updated);
    }

    private static String deriveTitle(String prompt) {
        String oneLine = prompt.strip().replaceAll("\\s+", " ");
        return oneLine.length() <= 48 ? oneLine : oneLine.substring(0, 48) + "…";
    }

    /**
     * Where a turn's events go — the sender's own stream and every other viewer of the agent — plus the agent and,
     * for a kind of agent another module runs differently (the SuperAgent), how its turns are set up.
     */
    record TurnStream(SseEmitter sender, LiveTurn live, Agent agent, AgentTurnCustomizer special,
                      com.superagent.core.timing.TurnTimer timer, String effort) {
    }

    private void send(TurnStream stream, StreamEventDto event) {
        send(stream.sender(), event);
        stream.live().publish(event);
    }

    private void send(SseEmitter emitter, StreamEventDto event) {
        try {
            emitter.send(SseEmitter.event().name(event.type()).data(event));
        } catch (IOException | IllegalStateException e) {
            // client disconnected or emitter already completed; nothing to do
            log.debug("SSE send dropped ({}): {}", event.type(), e.getMessage());
        }
    }

    private static SessionDto toDto(ChatSession s) {
        return new SessionDto(s.id(), s.title(), s.agentType().name().toLowerCase(),
                s.status().name().toLowerCase(), s.agentId(), s.createdAt(), s.updatedAt());
    }

    private MessageDto toMessageDto(String sessionId, ChatMessage m) {
        List<String> urls = m.role() == MessageRole.USER
                ? images.urls(ApiPaths.SESSIONS + "/" + sessionId + "/messages", sessionId, m.id()) : List.of();
        return new MessageDto(m.id(), m.role().name().toLowerCase(), m.content(), m.createdAt(), urls,
                m.author(), m.author() == null ? null : displayName(m.author()));
    }

    // --- live view of a turn, for the other members of a shared agent ---

    /**
     * A turn in progress: who started it, and every event the sender's stream got, so each viewer of the agent
     * sees the same thing (thinking, tool calls, text, task and file cards). A viewer who joins late gets the
     * events so far, then the rest as they happen. Consecutive text / thinking deltas are merged to keep the
     * replay short.
     */
    static final class LiveTurn {
        private final String by;
        private final String byName;
        private final Instant startedAt;
        private final StringBuilder text = new StringBuilder();
        private final List<StreamEventDto> events = new ArrayList<>();
        private final List<SseEmitter> watchers = new java.util.concurrent.CopyOnWriteArrayList<>();
        private final Map<SseEmitter, String> watchedBy = new ConcurrentHashMap<>();
        private String activity;
        private boolean ended;
        private boolean interrupted;
        private SseEmitter sender;

        LiveTurn(String by, String byName, Instant startedAt) {
            this.by = by;
            this.byName = byName;
            this.startedAt = startedAt;
        }

        String by() {
            return by;
        }

        String byName() {
            return byName;
        }

        synchronized void publish(StreamEventDto event) {
            if (interrupted) {
                return;
            }
            if ("text".equals(event.type()) && event.payload() != null) {
                text.append(event.payload());
            } else if ("tool_use".equals(event.type()) && event.payload() != null) {
                activity = event.payload().length() > 200 ? event.payload().substring(0, 200) + "…" : event.payload();
            }
            StreamEventDto last = events.isEmpty() ? null : events.get(events.size() - 1);
            if (last != null && last.type().equals(event.type()) && event.payload() != null
                    && ("text".equals(event.type()) || "thinking".equals(event.type()))) {
                events.set(events.size() - 1, new StreamEventDto(last.type(), event.seq(),
                        (last.payload() == null ? "" : last.payload()) + event.payload()));
            } else {
                events.add(event);
            }
            watchers.forEach(w -> deliver(w, event));
        }

        /** Replays the turn so far to a new viewer, then keeps it posted until the turn ends. */
        synchronized void watch(SseEmitter watcher) {
            watch(watcher, null);
        }

        synchronized void watch(SseEmitter watcher, String user) {
            events.forEach(e -> deliver(watcher, e));
            if (ended) {
                watcher.complete();
                return;
            }
            watchers.add(watcher);
            if (user != null) {
                watchedBy.put(watcher, user);
            }
            Runnable drop = () -> {
                watchers.remove(watcher);
                watchedBy.remove(watcher);
            };
            watcher.onCompletion(drop);
            watcher.onTimeout(drop);
            watcher.onError(e -> drop.run());
        }

        /**
         * The server is going down: the sender and every viewer get one {@code interrupted} event and their streams
         * close; whatever the turn still sends is dropped.
         */
        synchronized void interrupt() {
            if (interrupted || ended) {
                return;
            }
            interrupted = true;
            StreamEventDto event = new StreamEventDto(INTERRUPTED, -1, SERVER_RESTART);
            events.add(event);
            if (sender != null) {
                deliver(sender, event);
                sender.complete();
            }
            watchers.forEach(w -> deliver(w, event));
            end();
        }

        /** Ends the streams {@code user} is watching this turn on. */
        synchronized void drop(String user) {
            watchedBy.forEach((w, who) -> {
                if (user.equals(who)) {
                    watchers.remove(w);
                    watchedBy.remove(w);
                    w.complete();
                }
            });
        }

        synchronized boolean interrupted() {
            return interrupted;
        }

        synchronized void sender(SseEmitter sender) {
            this.sender = sender;
        }

        synchronized void end() {
            ended = true;
            watchers.forEach(SseEmitter::complete);
            watchers.clear();
        }

        synchronized LiveTurnDto toDto(String sessionId) {
            return new LiveTurnDto(true, by, byName, startedAt, text.toString(), activity, sessionId);
        }

        private void deliver(SseEmitter watcher, StreamEventDto event) {
            try {
                watcher.send(SseEmitter.event().name(event.type()).data(event));
            } catch (IOException | IllegalStateException e) {
                watchers.remove(watcher); // that viewer left; the turn goes on
            }
        }
    }

    private Optional<LiveTurn> liveTurn(ChatSession session) {
        return Optional.ofNullable(liveTurns.get(session.agentId() != null && !session.agentId().isBlank()
                ? session.agentId() : session.id()));
    }

    /** What every viewer of the session polls: is a turn running, whose, and its text so far. */
    public LiveTurnDto live(String sessionId) {
        ChatSession session = store.findSession(sessionId).orElseThrow(() -> new SessionNotFoundException(sessionId));
        return liveTurn(session).map(t -> t.toDto(currentSessionId(session.agentId()))).orElse(new LiveTurnDto(false, null, null, null, null, null,
                session.agentId() == null || session.agentId().isBlank() ? session.id() : currentSessionId(session.agentId())));
    }

    /**
     * A viewer's live feed of the running turn: the same events the sender's stream carries, from the start.
     * With no turn running it ends at once with a single "idle" event.
     */
    public SseEmitter watchLive(String sessionId) {
        return watchLive(sessionId, null);
    }

    /** As above, as {@code user}: their stream is cut if they lose access while the turn is still running. */
    public SseEmitter watchLive(String sessionId, String user) {
        ChatSession session = store.findSession(sessionId).orElseThrow(() -> new SessionNotFoundException(sessionId));
        SseEmitter watcher = new SseEmitter(sseTimeoutMs);
        Optional<LiveTurn> live = liveTurn(session);
        if (live.isEmpty()) {
            send(watcher, new StreamEventDto("idle", -1, null));
            watcher.complete();
        } else {
            live.get().watch(watcher, user);
        }
        return watcher;
    }

    /** Someone left or was removed from the agent: a turn they're watching stops reaching them at once. */
    public void stopWatching(String agentId, String user) {
        LiveTurn live = agentId == null ? null : liveTurns.get(agentId);
        if (live != null && user != null) {
            live.drop(user);
        }
    }

    private String displayName(String userId) {
        if (userId == null) {
            return "有人";
        }
        if (users == null) { // tests without people
            return userId;
        }
        return users.findById(userId).map(u -> u.displayName() == null || u.displayName().isBlank()
                ? u.username() : u.displayName()).orElse(userId);
    }

    @PreDestroy
    void shutdown() {
        executor.shutdownNow();
    }

    // --- server shutdown: replies in progress end with a clear event, not a dropped connection ---

    @Override
    public void start() {
        lifecycleRunning = true;
    }

    @Override
    public void stop() {
        lifecycleRunning = false;
        shuttingDown = true;
        int cut = liveTurns.size();
        liveTurns.values().forEach(LiveTurn::interrupt);
        activeRuns.values().forEach(Cancellation::cancel);
        if (cut > 0) {
            log.info("shutdown: {} reply(ies) in progress interrupted", cut);
        }
        long deadline = System.currentTimeMillis() + 5000; // let the turns store what they had
        synchronized (activeRuns) {
            while (!activeRuns.isEmpty() && System.currentTimeMillis() < deadline) {
                try {
                    activeRuns.wait(200);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }

    @Override
    public boolean isRunning() {
        return lifecycleRunning;
    }

    /** First to stop: before tasks wind down and before the web server waits on open requests (these streams). */
    @Override
    public int getPhase() {
        return Integer.MAX_VALUE;
    }
}
