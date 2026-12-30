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
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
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
import java.util.concurrent.CopyOnWriteArrayList;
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
    /** Messages waiting for their agent's running turn to end, by agent; guarded by {@link #turnLine}. */
    private final Map<String, java.util.Deque<Waiting>> waiting = new java.util.HashMap<>();
    /** Taking, handing over and releasing an agent's turn, and its line, happen under this lock. */
    private final Object turnLine = new Object();
    /** The company-wide live turns (null in tests without storage): what other routers read, and where they read ours. */
    private com.superagent.core.chat.LiveTurnStore liveStore;
    private com.superagent.core.chat.LiveTurnNotifier liveNotifier;
    private com.superagent.cluster.ClusterNodeService clusterNode;
    private com.superagent.cluster.ClusterPeerClient clusterPeer;
    private AutoCloseable liveListening;
    /** Watchers of a turn running on another router, by company + "|" + sessionId. */
    private final Map<String, java.util.List<RemoteWatcher>> remoteWatchers = new ConcurrentHashMap<>();
    private final java.util.concurrent.ScheduledExecutorService liveTicker =
            Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "live-turn");
                t.setDaemon(true);
                return t;
            });
    /** The stream event that ends a reply the server's shutdown cut short; the page asks the user to send it again. */
    static final String INTERRUPTED = "interrupted";
    static final String SERVER_RESTART = "server_restart";
    private volatile boolean lifecycleRunning;
    private volatile boolean shuttingDown;
    /** How long replies in progress get to finish on shutdown before they are interrupted. */
    @org.springframework.beans.factory.annotation.Value("${superagent.shutdown.grace:120s}")
    private java.time.Duration shutdownGrace = java.time.Duration.ofSeconds(120);
    private final ExecutorService executor = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "agent-turn");
        t.setDaemon(true);
        return t;
    });
    /** Ends a reply that went past the company's time limit for one. */
    private final java.util.concurrent.ScheduledExecutorService turnClock = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "chat-turn-clock");
        t.setDaemon(true);
        return t;
    });

    private final Path workspaceRoot;
    private final SettingsService settingsService;
    private final ProviderService providerService;
    private CredentialService credentials; // null in tests: runs use the server's environment
    private com.superagent.platform.provider.CliKeyPolicy cliKeyPolicy; // null in tests: no refusal
    private ModelRunLeaseService modelRunLeases; // null: CLI still gets the company key
    private final ImageAttachmentStore images;
    private final FileService files;
    private final String defaultModel;
    private List<String> allowedTools;
    @org.springframework.beans.factory.annotation.Value("${superagent.mcp.compact-chat:true}")
    private boolean compactChat;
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
    void setLiveStore(com.superagent.core.chat.LiveTurnStore liveStore) {
        this.liveStore = liveStore;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setLiveNotifier(com.superagent.core.chat.LiveTurnNotifier liveNotifier) {
        this.liveNotifier = liveNotifier;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setClusterNode(com.superagent.cluster.ClusterNodeService clusterNode) {
        this.clusterNode = clusterNode;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setClusterPeer(com.superagent.cluster.ClusterPeerClient clusterPeer) {
        this.clusterPeer = clusterPeer;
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
            // Expose SuperAgent's own MCP so the chat agent can create/steer tasks as tools. The per-turn allowlist
            // also gets the concrete names offered for the run's grant (see McpToolCatalog).
            this.mcpGrants = mcpGrants;
            tools.addAll(SUPERAGENT_MCP_TOOLS);
            tools.addAll(McpGrants.REQUIREMENT_TOOLS);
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

    private com.superagent.core.observability.SpanRecorder observability; // null in tests: nothing is recorded

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setObservability(com.superagent.core.observability.SpanRecorder observability) {
        this.observability = observability;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setCredentials(CredentialService credentials) {
        this.credentials = credentials;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setCliKeyPolicy(com.superagent.platform.provider.CliKeyPolicy cliKeyPolicy) {
        this.cliKeyPolicy = cliKeyPolicy;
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
        if (access != null) {
            access.useProjects(projects);
        }
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setConnectors(com.superagent.platform.connector.ConnectorService connectors) {
        this.connectors = connectors;
    }

    private com.superagent.runtime.mcp.McpToolCatalog toolCatalog; // null in tests: the static lists apply

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setToolCatalog(com.superagent.runtime.mcp.McpToolCatalog toolCatalog) {
        this.toolCatalog = toolCatalog;
    }

    /** Adds the concrete built-in MCP tools offered to this grant; the MCP endpoint offers and checks the same set. */
    private List<String> withBuiltinMcpTools(List<String> tools, McpGrants.Grant grant, AgentTurnCustomizer special) {
        if (grant == null || special != null || compactChat || toolCatalog == null) {
            return tools;
        }
        java.util.LinkedHashSet<String> all = new java.util.LinkedHashSet<>(tools);
        all.addAll(toolCatalog.toolNames(grant));
        return new ArrayList<>(all);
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
        String projectId = projects == null || agentId == null ? null : projects.projectOfAgent(agentId).orElse(null);
        String workspace = newWorkspace(id, agentOwner, runOn(agentOwner, agentId), projectId);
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
        return ensureDetachedSession(id, title, null);
    }

    /** As above, for {@code owner}'s own work (their sandbox when the deployment runs strong isolation). */
    public ChatSession ensureDetachedSession(String id, String title, String owner) {
        return ensureDetachedSession(id, title, owner, null);
    }

    /** As above, in the project's own sandbox when {@code projectId} is given (the project SuperAgent's rounds). */
    public ChatSession ensureDetachedSession(String id, String title, String owner, String projectId) {
        return store.findSession(id).orElseGet(() -> {
            String workspace = newWorkspace(id, owner, com.superagent.worker.hub.RunLocations.CLOUD, projectId);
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
     * The session an agent's turn on {@code model} runs in. It keeps the current session while that session's
     * workspace still fits where the turn runs and its CLI can resume the conversation — another model on the same
     * CLI resumes it too, on the new model (context and prompt cache carry over). A turn on another CLI starts a new
     * session (same workspace, so files carry over), and the agent's long-term memory — not the old conversation —
     * is what the new one starts from.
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
        boolean modelSwitch = current != null && memory.modelChanged(agent.id(), model);
        if (current == null || (modelSwitch && !sameCli(current, model))) {
            boolean switching = current != null;
            String previous = memory.lastModel(agent.id());
            String workspace = current == null ? null
                    : fits && (placement == null || placement.usable(current.workspaceDir())) ? current.workspaceDir()
                    : earlierWorkspace(agent, runOn, speaker);
            current = startSession(agent, workspace,
                    model, !switching ? ChatSession.FIRST : modelDown ? ChatSession.MODEL_DOWN : ChatSession.MODEL_CHANGED,
                    speaker, runOn);
            log.info("agent {} starts session {} on model {}", agent.id(), current.id(), model);
            runLog.info(agent, AgentLogService.SESSION, "开新会话 #" + sessionNumber(agent.id(), current.id())
                    + (switching ? "（切换模型：" + modelLabel(previous) + " → " + modelLabel(model) + "）" : "（首次对话）"),
                    switching ? "新会话从 Agent 记忆和最近的对话原文继续" : null);
            if (switching) {
                memory.consolidateSoon(agent);
            }
        } else if (!fits && ownEarlier(agent, model, runOn, speaker).isPresent()) {
            // Members of a shared agent take turns on their own computers: each goes back to the conversation they
            // had there, its CLI context intact; what the others said meanwhile comes with the message (see send).
            current = ownEarlier(agent, model, runOn, speaker).get();
            log.info("agent {} goes back to session {} for {}'s turn ({})", agent.id(), current.id(), speaker, runOn);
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
        if (current.model() == null ? model != null : !current.model().equals(model)) {
            current = current.withModel(model);
            store.updateSession(current);
        }
        // No length rule: a long conversation is compacted by the CLI itself (see the compaction notes in the chat).
        memory.recordModel(agent, model);
        return current;
    }

    /** Whether {@code model} runs on the CLI this conversation is with, so that CLI can resume it. */
    private boolean sameCli(ChatSession session, String model) {
        return cliOf(model).map(type -> type == session.agentType()).orElse(true);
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
        return newWorkspace(id, owner, runOn, null);
    }

    private String newWorkspace(String id, String owner, String runOn, String projectId) {
        if (placement == null) {
            return TenantPaths.of(workspaceRoot).resolve(id).toString();
        }
        return projectId == null ? placement.place("chats", id, null, owner, runOn)
                : placement.placeInProject(projectId, "chats", id, null, owner, runOn);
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

    /**
     * The conversation {@code speaker} last had with this agent where their turn runs now, on this model, that its CLI
     * can resume: going back to it keeps its context, where a new one would rebuild it from memory on every change of
     * speaker. The most recently used one, so a conversation rotated away (failures, overflow) is never picked again.
     */
    private Optional<ChatSession> ownEarlier(Agent agent, String model, String runOn, String speaker) {
        if (placement == null || model == null) {
            return Optional.empty();
        }
        return store.listSessionsByAgent(agent.id()).stream()
                .filter(s -> s.status() == SessionStatus.ACTIVE && s.agentSessionId() != null && s.workspaceDir() != null
                        && sameCli(s, model) && s.updatedAt() != null)
                .filter(s -> placement.fits(s.workspaceDir(), runOn, speaker) && placement.usable(s.workspaceDir()))
                .max(Comparator.comparing(ChatSession::updatedAt));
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
            String projectId = projects == null ? null : projects.projectOfAgent(agent.id()).orElse(null);
            workspaceDir = newWorkspace(id, com.superagent.worker.hub.RunLocations.MY_COMPUTER.equals(runOn) ? speaker
                    : agent.owner(), runOn, projectId);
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

    /**
     * The agent's whole conversation, in the order it was said. A shared agent's members each go on in their own
     * session, so sessions overlap in time: their messages are merged by time, and a new segment starts wherever
     * the next message comes from another session (the same session can have several segments).
     */
    public List<ChatSegmentDto> agentHistory(String agentId) {
        List<ChatSession> sessions = historySessions(agentId);
        List<ChatMessage> said = new ArrayList<>();
        sessions.forEach(s -> said.addAll(store.listMessages(s.id())));
        // Stable: equal times keep session order, then each session's own order.
        said.sort(Comparator.comparing(ChatMessage::createdAt));
        java.util.Map<String, Instant> started = new java.util.HashMap<>();
        sessions.forEach(s -> started.put(s.id(), s.createdAt()));
        List<ChatSegmentDto> segments = new ArrayList<>();
        String current = null;
        List<MessageDto> run = null;
        for (ChatMessage m : said) {
            if (!m.sessionId().equals(current)) {
                current = m.sessionId();
                run = new ArrayList<>();
                segments.add(new ChatSegmentDto(current, started.get(current), run));
            }
            run.add(toMessageDto(current, m));
        }
        return segments;
    }

    /** The sessions {@link #agentHistory} reads, oldest first. */
    public List<String> agentHistorySessions(String agentId) {
        return historySessions(agentId).stream().map(ChatSession::id).toList();
    }

    private List<ChatSession> historySessions(String agentId) {
        return store.listSessionsByAgent(agentId).stream()
                .filter(s -> s.status() != SessionStatus.DELETED)
                .sorted(Comparator.comparing(ChatSession::createdAt))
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
        return access().permits(user, agentId, com.superagent.agent.AgentPermissions.USE);
    }

    private com.superagent.agent.AgentPermissions access; // null until first use when not wired (tests)

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setAccess(com.superagent.agent.AgentPermissions access) {
        this.access = access;
    }

    private com.superagent.agent.AgentPermissions access() {
        if (access == null) {
            access = new com.superagent.agent.AgentPermissions(agentStore, members);
            access.useProjects(projects);
        }
        return access;
    }

    /** The agents the user can open that are answering right now, so the sidebar can mark them while they look elsewhere. */
    public List<String> replyingAgents(String user) {
        if (user == null) {
            return List.of();
        }
        java.util.Set<String> ids = new java.util.LinkedHashSet<>(liveTurns.keySet());
        if (liveStore != null && TenantContext.current().isPresent()) {
            try {
                for (com.superagent.core.chat.LiveTurnRow r : liveStore.running(Instant.now())) {
                    if (r.agentId() != null && !r.agentId().isBlank() && !nodeId().equals(r.ownerNode())) {
                        ids.add(r.agentId());
                    }
                }
            } catch (RuntimeException e) {
                log.debug("could not read the running turns: {}", e.getMessage());
            }
        }
        return ids.stream().filter(id -> canOpenAgent(id, user)).toList();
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
        if (clusterNode != null && clusterNode.draining()) {
            throw new ChatBusyException("这个节点正在排空，请稍后再试");
        }
        com.superagent.core.timing.TurnTimer timer = new com.superagent.core.timing.TurnTimer(); // from the request on
        if (quotas != null) {
            quotas.checkBudget();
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
        // One turn at a time: in a shared agent, another member's turn may be running. The message then waits in
        // line and starts when the turns ahead of it end (nothing is saved until then, so a question stays next to
        // its answer). Occupy the slot *before* sessionForTurn so the too-long check (which may block up to 90s
        // waiting for a handoff summary) doesn't widen the race window between the busy-check and the reservation.
        String liveKey = agent != null ? agent.id() : sessionId;
        TurnRequest request = new TurnRequest(content, uploads, fileIds, user, pickedModel, requestedEffort, timer);
        LiveTurn earlyLive = null;
        if (agent != null) {
            LiveTurn mine = new LiveTurn(user, displayName(user), Instant.now());
            synchronized (turnLine) {
                LiveTurn running = liveTurns.putIfAbsent(liveKey, mine);
                if (running != null) {
                    return queueBehind(liveKey, running, mine.byName(), session, agent, special, request);
                }
            }
            earlyLive = mine;
        } else {
            LiveTurn running = liveTurns.get(liveKey);
            if (running != null) {
                throw new ChatBusyException(running.byName() + " 触发的回复正在进行中，请稍候");
            }
        }
        return begin(session, agent, special, liveKey, earlyLive, request, null);
    }

    /** What one message asks for, kept as sent while it waits in line. */
    private record TurnRequest(String content, List<ImageUploadDto> uploads, List<String> fileIds, String user,
                               String pickedModel, String requestedEffort, com.superagent.core.timing.TurnTimer timer) {
    }

    /**
     * Starts the turn in the slot already taken ({@code earlyLive}; null for a session without an agent), streaming
     * to {@code given} when the message waited in line, else to a new stream.
     */
    private SseEmitter begin(ChatSession session, Agent agent, AgentTurnCustomizer special, String liveKey,
                             LiveTurn earlyLive, TurnRequest request, SseEmitter given) {
        String sessionId = session.id();
        String content = request.content();
        List<ImageUploadDto> uploads = request.uploads();
        List<String> fileIds = request.fileIds();
        String user = request.user();
        String pickedModel = request.pickedModel();
        String requestedEffort = request.requestedEffort();
        com.superagent.core.timing.TurnTimer timer = request.timer();
        // The agent's turn may be running on another router: live turns are company-wide, and still one at a time.
        com.superagent.core.chat.LiveTurnRow elsewhere = runningElsewhere(agent != null ? agent.id() : null, sessionId);
        if (elsewhere != null) {
            release(liveKey, earlyLive);
            throw new ChatBusyException((elsewhere.byName() == null ? "有人" : elsewhere.byName())
                    + " 触发的回复正在进行中，请稍候");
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
        // Document standards belong to document/task execution, not every conversational message.
        // A chat can obtain relevant standards on demand through its scoped skill tools.
        final String systemPrompt = instructions(agent, special, user);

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
        // In a shared agent (a project's lead: every member's) the model must know who is asking, to tell their requests apart.
        if (agent != null && (!members.members(agent.id()).isEmpty() || (projects != null && projects.isLead(agent.id())))) {
            prompt = "[" + displayName(user) + "]：" + prompt;
        }

        SseEmitter emitter = given != null ? given : newStream(streamTimeoutMs(0));
        String assistantMessageId = UUID.randomUUID().toString();
        Cancellation cancellation = new Cancellation();
        if (shuttingDown) {
            release(liveKey, earlyLive); // release the early reservation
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
        if (liveStore != null && TenantContext.current().isPresent()) {
            live.attach(sessionId, agent == null ? "" : agent.id(), nodeId(), TenantContext.current().get(), liveStore);
        }

        ChatSession turn = session;
        // A session's first turn starts from memory plus the latest messages; later turns resume their history
        // (the memory alone still rides along, for when the CLI has to start over on its own).
        String agentMemory = agent == null ? null
                : session.agentSessionId() == null ? chatMemoryContext(agent, userMessageId, user)
                : compactChat ? memory.chatMemory(agent) : memory.read(agent);
        // A resumed conversation hasn't seen what was said in the agent's other ones since (a shared agent's members).
        String missed = agent == null || session.agentSessionId() == null ? null : memory.missedSince(session, this::displayName);
        String turnPrompt = missed == null ? prompt : missed + prompt;
        executor.execute(TenantContext.wrap(() -> {
            try {
                // A person waits for this reply: on full Workers, a minute at most, then they're told they're busy.
                com.superagent.core.process.RunQueue.within(com.superagent.core.process.RunQueue.CHAT, () ->
                        runTurn(agent, turn, agentType, runner, model, systemPrompt, agentMemory, turnPrompt, attached,
                                user, userMessageId, assistantMessageId, new TurnStream(emitter, live, agent, special, timer, turnEffort), cancellation));
            } finally {
                live.finish(liveStore, com.superagent.core.chat.LiveTurnRow.DONE);
                release(liveKey, live);
                live.end();
            }
        }));
        return emitter;
        } catch (RuntimeException | Error e) {
            // sessionForTurn or other setup threw: release the early reservation so the next message isn't blocked
            release(liveKey, earlyLive);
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
        // The composer offers what the model list calls usable, so the check here follows the same rule.
        Optional<String> cli = isOwnComputerModel(model)
                ? Optional.of(com.superagent.api.provider.ChatModelsDto.localCli(model))
                : (modelRouter == null ? Optional.<String>empty() : modelRouter.cliFor(model))
                        .or(() -> providerService == null ? Optional.empty() : providerService.cliFor(model));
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

    /**
     * Starts the CLI {@code user}'s next message to this agent will run on, while they are still typing it, so it is
     * up by the time they send (Qoder takes seconds to start). Only where that turn would go as prepared here: on
     * their own computer, in the agent's current conversation, on the same model, with no reply running. Started in
     * the background; false when there is nothing to start ahead.
     */
    public boolean prewarm(String agentId, String user, String pickedModel, String requestedEffort) {
        Agent agent = agentStore.find(agentId).orElse(null);
        ChatSession session = agent == null ? null : currentSession(agent.id()).orElse(null);
        if (session == null || !canAccess(session, user) || liveTurns.containsKey(agent.id()) || shuttingDown
                || personalRuns == null) {
            return false;
        }
        AgentTurnCustomizer special = customizers == null ? null
                : customizers.orderedStream().filter(c -> c.handles(agent)).findFirst().orElse(null);
        String model;
        try {
            model = pickedModel != null && cliOf(pickedModel).isPresent() ? pickedModel : resolveModel(agent, user);
        } catch (RuntimeException e) {
            return false; // no model to run: the message itself will say so
        }
        String runOn = runOn(user, agent.id());
        if (memory.modelChanged(agent.id(), model) && !sameCli(session, model)) {
            return false; // that turn starts another conversation
        }
        if (placement != null && (!placement.fits(session.workspaceDir(), runOn, user) || !placement.usable(session.workspaceDir()))) {
            // A shared agent last spoken to elsewhere: their turn goes back to their own conversation, if they have one.
            session = ownEarlier(agent, model, runOn, user).orElse(null);
            if (session == null) {
                return false; // that turn starts another conversation
            }
        }
        if (!personalRuns.ownerOf(session.workspaceDir()).filter(user::equals).isPresent()) {
            return false; // ahead of time only on their own computer
        }
        AgentType agentType = cliOf(model).orElse(session.agentType());
        AgentRunner runner = runners.get(agentType);
        if (runner == null) {
            return false;
        }
        String prewarmId = UUID.randomUUID().toString();
        McpGrants.Grant grant = special != null ? special.openGrant(agent, user, session, prewarmId, CORE_TOOLS) // not a turn: counts none
                : mcpGrants == null ? null
                        : mcpGrants.openChat(user, agent.id(), session.id(), prewarmId, session.workspaceDir(), null);
        Runnable release = grant == null ? () -> { } : () -> mcpGrants.close(grant);
        try {
            List<McpServerSpec> connected = connectors == null ? List.of() : connectors.mcpServersFor(user);
            List<String> chatRepos = special == null ? chatRepositoryAccess(agent, session, user).paths() : List.of();
            String agentSessionId = agentSessionIdFor(session, agentType);
            String agentMemory = session.agentSessionId() == null ? chatMemoryContext(agent, prewarmId, user)
                    : compactChat ? memory.chatMemory(agent) : memory.read(agent);
            String effort = ReasoningEffort.check(agentType.cliName(), requestedEffort);
            AgentRunRequest request = new AgentRunRequest(session.id(), agentSessionId, session.workspaceDir(), "", runModel(model),
                    withBuiltinMcpTools(turnTools(agent, special, connected, grant != null, chatRepos), grant, special),
                    skipPermissions && (special == null || special.runsCommands(agent)),
                    mcpGrants == null ? null : mcpGrants.withConnectorProxies(
                            grant == null ? null : mcpGrants.mcpConfig(grant), grant,
                            connectors == null ? List.of() : connectors.proxyTargets(user)),
                    instructions(agent, special, user), List.of(), agentMemory, null, runEffort(agentType, effort));
            if (!chatRepos.isEmpty()) {
                request = request.withAddDirs(chatRepos);
            }
            String company = com.superagent.core.tenant.TenantContext.current().orElse(null);
            if (company != null) {
                request = request.withEgressDomain(company + "/" + user + "/session:" + session.id());
            }
            AgentRunRequest ahead = personalRuns.onTheirAccount(request);
            executor.execute(TenantContext.wrap(() -> runner.prewarmChat(ahead, release)));
            return true;
        } catch (RuntimeException e) {
            release.run();
            throw e;
        }
    }

    /**
     * A turn's instructions: the character, then its project's shared context (every turn, so a resumed session sees
     * it current), then the index of the agent's skills (their full text is read on demand).
     */
    private String instructions(Agent agent, AgentTurnCustomizer special, String user) {
        String connectorSection = connectors == null || user == null ? null : connectors.agentPrompt(user);
        if (special != null) {
            return joinPrompt(special.systemPrompt(agent), connectorSection);
        }
        String skillIndex = skills.index(agent == null ? List.of() : skills.forAgent(agent.id(), agent.owner()), mcpGrants != null);
        String requirementsNow = agent == null || requirementOverview == null ? null
                : requirementOverview.forAgent(agent.id(), user).orElse(null);
        return joinPrompt(joinPrompt(joinPrompt(joinPrompt(joinPrompt(characterAndProject(agent, projects), requirementsNow),
                        skillIndex), toolRules(mcpGrants != null)), connectorSection),
                worksInTasks(agent) ? ChatTaskResults.guide(taskKinds) : null);
    }

    /** Display / tests without a payer: same as {@link #resolveModel(Agent, String)} with no user filter. */
    public String resolveModel(Agent agent) {
        return resolveModel(agent, null);
    }

    /**
     * Picks a model this payer can actually run: a company-authenticated CLI; a gateway-served CLI additionally
     * needs the company's own API key (the gateway never falls back to the machine's login).
     */
    public String resolveModel(Agent agent, String payerUserId) {
        if (modelRouter != null) {
            List<String> company = modelRouter.chatModels();
            List<String> usable = company.stream().filter(this::authenticatable).toList();
            if (!usable.isEmpty()) {
                return usable.get(0);
            }
            // None of the company's: a conversation on their own computer runs on a CLI there, on its own sign-in
            // (v0.4 §7). A company that runs everything on its employees' computers configures no key at all.
            java.util.Optional<String> own = ownComputerDefault(agent, payerUserId);
            if (own.isPresent()) {
                return own.get();
            }
            if (company.isEmpty() && placement != null && agent != null && payerUserId != null
                    && com.superagent.worker.hub.RunLocations.MY_COMPUTER.equals(runOn(payerUserId, agent.id()))
                    && !placement.theirComputerOnline(payerUserId)) {
                // Set to run on their computer, which isn't here: say that, not that the company has no models.
                throw new com.superagent.worker.hub.MyComputerOfflineException(
                        com.superagent.worker.hub.WorkspacePlacement.notOnline(null));
            }
            if (!company.isEmpty()) {
                throw new ForbiddenException(
                        "可用的模型需要本公司配置对应 CLI 的 API Key：请管理员在「模型」里添加");
            }
            throw new ForbiddenException(
                    "本公司还没有可用的大模型：请管理员在「模型」里为至少一个 CLI 配置 API Key，并确认默认/备份模型可用");
        }
        String model = settingsService.agentDefaultModel();
        return model != null ? model : defaultModel;
    }

    /** The first CLI on {@code user}'s own computer, when this agent's conversation with them runs there. */
    private java.util.Optional<String> ownComputerDefault(Agent agent, String user) {
        if (agent == null || user == null
                || !com.superagent.worker.hub.RunLocations.MY_COMPUTER.equals(runOn(user, agent.id()))) {
            return java.util.Optional.empty();
        }
        return ownComputerModels(user).stream().map(com.superagent.api.provider.ChatModelsDto.Model::id).findFirst();
    }

    /**
     * Direct + company-auth → OK. Gateway-served → the company's own API key (not the machine login) is required.
     * The CLI is the one the company's model list runs this model on (the same rule as the composer's picker);
     * only without a model list does the probed provider list decide, whose models count only once a check answered.
     */
    private boolean authenticatable(String model) {
        String cli = (modelRouter == null ? Optional.<String>empty() : modelRouter.cliFor(model))
                .or(() -> providerService.cliFor(model)).orElse(null);
        if (cli == null || !providerService.canAuthenticate(cli)) {
            return false;
        }
        if (modelRunLeases == null || !modelRunLeases.serves(cli)) {
            return true;
        }
        return credentials == null || credentials.hasOwnKey(cli);
    }

    /**
     * Stops the in-flight turn for a session, if any — or for its agent's current session, since a model
     * change moves the turn into a new session the page doesn't know about yet. When the turn runs on another
     * router, the stop is passed on as {@code user} (the caller), who the owner router authorizes again.
     */
    public void stopGeneration(String sessionId, String user) {
        // A message of the user's still waiting in line is taken out of it instead of stopping the running reply.
        String inLine = store.findSession(sessionId).map(ChatSession::agentId).filter(a -> !a.isBlank()).orElse(null);
        if (inLine != null && user != null && withdraw(inLine, user, "已取消排队，这条消息没有发出")) {
            return;
        }
        boolean local = activeRuns.containsKey(sessionId);
        Optional.ofNullable(activeRuns.get(sessionId)).ifPresent(Cancellation::cancel);
        Optional<String> agentId = store.findSession(sessionId).map(ChatSession::agentId).filter(a -> !a.isBlank());
        String agentSession = agentId.map(this::currentSessionId).orElse(null);
        if (agentSession != null && activeRuns.get(agentSession) instanceof Cancellation c) {
            c.cancel();
            local = true;
        }
        if (!local && user != null && liveStore != null && clusterPeer != null
                && TenantContext.current().isPresent()) {
            // Running on another router: ask that router to stop it, as this user.
            try {
                Optional<com.superagent.core.chat.LiveTurnRow> row = agentId.isPresent()
                        ? liveStore.runningByAgent(agentId.get(), Instant.now())
                        : liveStore.runningBySession(sessionId, Instant.now());
                row.filter(r -> !nodeId().equals(r.ownerNode())).ifPresent(r ->
                        clusterPeer.post(r.ownerNode(), ApiPaths.SESSIONS + "/"
                                        + URLEncoder.encode(r.sessionId(), StandardCharsets.UTF_8).replace("+", "%20")
                                        + "/stop",
                                user, TenantContext.current().get()));
            } catch (RuntimeException e) {
                log.warn("could not pass the stop on to the turn's router: {}", e.getMessage());
            }
        }
    }

    /** Stops locally only (no caller to pass a remote stop on as). */
    public void stopGeneration(String sessionId) {
        stopGeneration(sessionId, null);
    }

    /**
     * Stops every turn of {@code agentId} in flight on this node (the agent was suspended): its CLI process is
     * ended and the reply marked interrupted. Returns how many were stopped.
     */
    public int stopAgentTurns(String agentId) {
        if (agentId == null || agentId.isBlank()) {
            return 0;
        }
        int n = 0;
        LiveTurn live = liveTurns.get(agentId);
        if (live != null) {
            live.interrupt();
            n++;
        }
        for (ChatSession s : store.listSessionsByAgent(agentId)) {
            Cancellation c = activeRuns.get(s.id());
            if (c != null) {
                c.cancel();
                n++;
            }
        }
        return n;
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

    static String timeCapNote(int minutes) {
        return "\n\n⏱️ 这一轮已经做了 " + minutes + " 分钟，先停在这里：回复期间，其他成员发的消息都要排队等。"
                + "要做这么久的事更适合建成任务来做——回复「建成任务」我来整理任务参数；也可以回复「继续」接着做。";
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
        // A chat is for talking things over, and the agent's other members wait while it replies: past the limit
        // the reply stops and suggests a task. The SuperAgent is one person's own, so nobody waits on it.
        int maxMinutes = agent == null || emitter.special() != null || settingsService == null ? 0
                : settingsService.chatTurnMaxMinutes();
        java.util.concurrent.atomic.AtomicBoolean overTime = new java.util.concurrent.atomic.AtomicBoolean();
        java.util.concurrent.ScheduledFuture<?> clock = maxMinutes <= 0 ? null : turnClock.schedule(() -> {
            if (!cancellation.isCancelled()) {
                overTime.set(true);
                log.info("session {}: reply stopped after {} minutes", session.id(), maxMinutes);
                cancellation.cancel();
            }
        }, maxMinutes, java.util.concurrent.TimeUnit.MINUTES);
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
                attempt = attempt(moved, agentType, runner, model, systemPrompt, chatMemoryContext(agent, userMessageId, user),
                        prompt, attached, user, userMessageId, assistantMessageId, emitter, cancellation);
            }
            if (agent != null && !cancellation.isCancelled()) {
                if (!attempt.failed()) {
                    memory.recordSuccess(agent);
                } else if (overflowed(attempt) || memory.recordFailure(agent, attempt.error())) {
                    retried = true;
                    ChatSession fresh = overflowed(attempt) ? rotateForOverflow(agent, attempt.error()) : rotateSession(agent);
                    attempt = attempt(fresh, agentType, runner, model, systemPrompt,
                            chatMemoryContext(agent, userMessageId, user), prompt, attached, user, userMessageId,
                            assistantMessageId, emitter, cancellation);
                    if (attempt.failed()) {
                        memory.recordFailure(agent, attempt.error());
                    } else {
                        memory.recordSuccess(agent);
                    }
                }
            }
            if (overTime.get()) {
                String note = timeCapNote(maxMinutes);
                attempt = new Attempt(attempt.session(), attempt.text() + note, attempt.error(), attempt.agentSessionId());
                send(emitter, new StreamEventDto("text", -1, note));
            }
            store.appendMessage(new ChatMessage(assistantMessageId, attempt.session().id(),
                    MessageRole.ASSISTANT, storedReply(attempt.text(), attempt.error(), cancellation.isCancelled()), Instant.now()));
            saved = true;
            saveTiming(emitter, attempt.session().id(), assistantMessageId, user, model,
                    attempt.error() != null && !cancellation.isCancelled() ? com.superagent.core.observability.ObsStatus.ERROR
                            : cancellation.isCancelled() ? com.superagent.core.observability.ObsStatus.CANCELLED
                            : com.superagent.core.observability.ObsStatus.OK); // before "done": the page reloads then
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
                saveTiming(emitter, session.id(), assistantMessageId, user, model,
                        com.superagent.core.observability.ObsStatus.ERROR);
            }
            if (!emitter.live().interrupted()) {
                send(emitter, new StreamEventDto("error", -1, detail));
                emitter.sender().complete();
            }
        } finally {
            if (clock != null) {
                clock.cancel(false);
            }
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
                : credentials.current(cli, model);
        boolean managed = computerOf.isEmpty() && modelRunLeases != null && modelRunLeases.serves(cli);
        // Gateway: ensure the company has a Key (gateway will decrypt it), but inject only a run token into the CLI.
        // Issue the lease before UsageContext so CLI TOKENS share the same runId as gateway settlements.
        ModelRunLease lease = null;
        RunCredential runCredential = choice.credential();
        String managedRunId = null;
        if (managed) {
            if (choice.credential() == null || choice.credential().apiKey() == null || choice.credential().apiKey().isBlank()) {
                throw new ForbiddenException("本公司还没有配置 " + cli + " 的 API Key：模型网关不能使用机器上的登录态");
            }
            managedRunId = java.util.UUID.randomUUID().toString();
            // turnId = userMessageId (#34): tools / hops / retries keep this; a new user message starts a new turn.
            lease = modelRunLeases.issue(userMessageId, managedRunId, user, cli, model, java.time.Duration.ofHours(2));
            runCredential = new RunCredential(lease.runId(), lease.gatewayBaseUrl(), lease.token(), true);
        }
        if (cliKeyPolicy != null) {
            cliKeyPolicy.check(cli, runCredential);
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
        ChatRepositoryAccess repoAccess = special == null ? chatRepositoryAccess(emitter.agent(), session, user)
                : new ChatRepositoryAccess(List.of(), null);
        List<String> chatRepos = repoAccess.paths();
        List<String> tools = withBuiltinMcpTools(turnTools(emitter.agent(), special, connected, grant != null, chatRepos),
                grant, special);
        String sent = special != null ? special.prompt(emitter.agent(), session, prompt)
                : worksInTasks(emitter.agent()) ? taskResults.prompt(session.id(), prompt, emitter.agent().id(), user) : prompt;
        if (special == null && !chatRepos.isEmpty()) {
            sent += "\n\n这台机器上你可以直接修改以下目录（其他目录沙箱不允许写）：\n- " + String.join("\n- ", chatRepos);
        }
        if (special == null && repoAccess.reason() != null) {
            sent += "\n\n可写目录状态：" + repoAccess.reason()
                    + " 如果用户要求修改文件，请如实解释此限制及解决方法，不要声称已完成修改，也不要绕过沙箱。";
        }
        if (compactChat && grant != null) {
            sent += "\n\n本轮平台内部工具统一通过 internal(op,args) 调用。操作名保持原工具名；先用 describe 获取具体参数定义，再用该操作名执行。以工具实际返回的数据为准。";
        }
        if (special != null && turnTools != null) {
            sent = sent + "\n\n（文档、自动化、工作类型这些工具要在用户明确提到时才会带上；需要就请他说要做哪件事。）";
        }
        String promptHash = systemPrompt == null ? null : hashOf(systemPrompt);
        boolean injectPrompt = systemPrompt != null && !promptHash.equals(injectedPrompts.get(session.id()));
        AgentRunRequest request = new AgentRunRequest(session.id(), agentSessionId, session.workspaceDir(), sent, runModel(model),
                tools, skipPermissions && (special == null || special.runsCommands(emitter.agent())),
                mcpGrants == null ? null : mcpGrants.withConnectorProxies(
                        grant == null ? null : mcpGrants.mcpConfig(grant), grant,
                        connectors == null ? List.of() : connectors.proxyTargets(user)),
                injectPrompt ? systemPrompt : null, attached, agentMemory, runCredential, runEffort(agentType, emitter.effort()));
        if (special == null && !chatRepos.isEmpty()) request = request.withAddDirs(chatRepos);
        String company = com.superagent.core.tenant.TenantContext.current().orElse(null);
        if (company != null) {
            request = request.withEgressDomain(company + "/" + user + "/session:" + session.id());
        }
        try {
            runOnce(runner, request, sink, cancellation, error, session, emitter.timer());
            // The endpoint or key failed (auth, quota, server down) before anything was said: switch to the
            // next key in the pool and try the same turn once more, so the user rarely sees the failure.
            // Managed runs rotate Keys inside the gateway — do not put the next company Key into the CLI.
            boolean nothingSaid = textAccumulator.isEmpty() && resultText.get() == null;
            if (!managed && computerOf.isEmpty() && credentials != null && nothingSaid && error.get() != null
                    && !cancellation.isCancelled()) {
                Optional<CredentialService.Choice> next = credentials.failover(cli, model, choice, error.get());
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

    /**
     * Keeps where the reply's time went, shown under it, and the reply's trace ({@code turn:<session>:<reply>}, the
     * id its model calls are filed under); losing either must never cost the reply.
     */
    private void saveTiming(TurnStream stream, String sessionId, String messageId, String user, String model,
                            com.superagent.core.observability.ObsStatus status) {
        if (timings == null && observability == null) {
            return;
        }
        com.superagent.core.timing.TurnTiming timing;
        try {
            timing = stream.timer().finish(sessionId, messageId, null);
            if (timings != null) {
                timings.save(timing);
            }
        } catch (RuntimeException e) {
            log.warn("could not keep the timing of reply {}: {}", messageId, e.getMessage());
            return;
        }
        if (observability == null || timing.startedAt() == null || timing.finishedAt() == null) {
            return;
        }
        try {
            String traceId = "turn:" + sessionId + ":" + messageId;
            Agent agent = stream.agent();
            java.util.Map<String, Object> summary = new java.util.LinkedHashMap<>();
            summary.put("title", agent != null && agent.name() != null ? agent.name() : "chat");
            summary.put("sessionId", sessionId);
            if (model != null) {
                summary.put("model", model);
            }
            observability.startTrace(new com.superagent.core.observability.ObsTrace(traceId, "CHAT", messageId, user,
                    agent == null ? null : agent.id(), null, timing.startedAt(), null,
                    com.superagent.core.observability.ObsStatus.RUNNING, summary)).end(status, summary);
            com.superagent.core.observability.TurnSpans.record(observability, traceId, timing, model, "reply",
                    java.util.Map.of(), status);
        } catch (RuntimeException e) {
            log.warn("could not record the trace of reply {}: {}", messageId, e.getMessage());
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

    private String chatMemoryContext(Agent agent, String messageId, String user) {
        return compactChat ? memory.chatContext(agent, Set.of(messageId), user)
                : memory.context(agent, Set.of(messageId), user);
    }

    /**
     * The CLI's tools for a turn: the agent's own (a SuperAgent's built-in ones only), its connectors', the chat MCP
     * ones behind one internal tool in a compact chat, and Edit / Write where it may change project repositories.
     */
    private List<String> turnTools(Agent agent, AgentTurnCustomizer special, List<McpServerSpec> connected, boolean granted,
                                   List<String> chatRepos) {
        List<String> tools = allowedTools;
        if (special != null) {
            // The built-in tools only: the chat MCP tools belong to a CHAT grant, not this agent's own.
            boolean shell = special.runsCommands(agent);
            tools = new ArrayList<>(allowedTools.stream().filter(t -> !t.startsWith("mcp__") && (shell || !t.equals("Bash"))).toList());
            tools.addAll(special.tools(agent));
        }
        if (!connected.isEmpty()) {
            tools = new ArrayList<>(tools);
            tools.addAll(com.superagent.platform.connector.ConnectorService.toolPatterns(connected));
        }
        if (compactChat && granted) {
            tools = new ArrayList<>(tools.stream().filter(t -> !t.startsWith("mcp__superagent__")).toList());
            tools.add("mcp__superagent__internal");
        }
        if (!chatRepos.isEmpty() && special == null) {
            tools = new ArrayList<>(tools);
            if (!tools.contains("Edit")) tools.add("Edit");
            if (!tools.contains("Write")) tools.add("Write");
        }
        return tools;
    }

    /** local:<cli> runs the CLI's own default model, local:<cli>/<model> that model of its account (the CLI gets it). */
    private static String runModel(String model) {
        return isOwnComputerModel(model) ? com.superagent.api.provider.ChatModelsDto.localModel(model) : model;
    }

    /** The effort for this attempt's CLI, only where it takes one (a model that couldn't run may have moved the turn). */
    private String runEffort(AgentType agentType, String effort) {
        String e = effortFor(agentType.cliName(), effort);
        return ReasoningEffort.accepts(agentType.cliName(), e) ? e : null;
    }

    record ChatRepositoryAccess(List<String> paths, String reason) { }

    List<String> chatRepositories(Agent agent, ChatSession session, String user) {
        return chatRepositoryAccess(agent, session, user).paths();
    }

    ChatRepositoryAccess chatRepositoryAccess(Agent agent, ChatSession session, String user) {
        if (session == null || placement == null || user == null) {
            return new ChatRepositoryAccess(List.of(), "无法确认执行机器，请联系管理员检查配置。");
        }
        List<String> dirs = placement.chatWriteDirs(session.workspaceDir(), user);
        if (dirs.isEmpty()) {
            return new ChatRepositoryAccess(List.of(),
                    "这台执行机器没有设置允许 Agent 修改的目录（本机：superagent.worker.local.roots；个人电脑：SUPERAGENT_ALLOWED_DIRS）。");
        }
        return new ChatRepositoryAccess(dirs, null);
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

    // --- the line: a member's message sent while another member's turn runs waits for it ---

    /** How many messages may wait for one agent; each person has at most one of them. */
    static final int MAX_WAITING = 5;

    /** A message in line: its stream is open, nothing is saved yet. */
    private static final class Waiting {
        final TurnRequest request;
        final String byName;
        final SseEmitter emitter;
        Runnable start;
        LiveTurn live;

        Waiting(TurnRequest request, String byName, SseEmitter emitter) {
            this.request = request;
            this.byName = byName;
            this.emitter = emitter;
        }
    }

    /** Called holding {@link #turnLine}, with {@code running} in the agent's slot. */
    private SseEmitter queueBehind(String key, LiveTurn running, String byName, ChatSession session, Agent agent,
                                   AgentTurnCustomizer special, TurnRequest request) {
        if (shuttingDown) {
            throw new ChatBusyException("服务正在重启，请稍后再发送");
        }
        java.util.Deque<Waiting> line = waiting.computeIfAbsent(key, k -> new java.util.ArrayDeque<>());
        if (line.stream().anyMatch(w -> w.request.user().equals(request.user()))) {
            throw new ChatBusyException("你已经有一条消息在排队，等它开始后再发下一条");
        }
        if (line.size() >= MAX_WAITING) {
            throw new ChatBusyException(running.byName() + " 触发的回复正在进行中，排队的消息也满了，请稍候再发");
        }
        Waiting w = new Waiting(request, byName, newStream(streamTimeoutMs(line.size() + 1)));
        w.start = TenantContext.wrap(() -> startQueued(key, w, session, agent, special));
        line.addLast(w);
        log.info("agent {}: {}'s message waits behind {} ({} in line)", key, request.user(), running.by(), line.size());
        send(w.emitter, queuedEvent(running.byName(), line.size() - 1));
        return w.emitter;
    }

    /** Frees the agent's slot taken by {@code live}, or hands it to the first message in line. */
    private void release(String key, LiveTurn live) {
        if (live == null) {
            return;
        }
        Waiting next = null;
        synchronized (turnLine) {
            if (!liveTurns.remove(key, live)) {
                return;
            }
            java.util.Deque<Waiting> line = waiting.get(key);
            if (line != null && !shuttingDown) {
                next = line.pollFirst();
                if (line.isEmpty()) {
                    waiting.remove(key);
                }
            }
            if (next != null) {
                next.live = new LiveTurn(next.request.user(), next.byName, Instant.now());
                liveTurns.put(key, next.live);
            }
        }
        if (next != null) {
            announce(key);
            executor.execute(next.start);
        }
    }

    /** Tells each message in line who it waits for and how many are ahead of it. */
    private void announce(String key) {
        List<Waiting> line;
        LiveTurn running;
        synchronized (turnLine) {
            line = List.copyOf(waiting.getOrDefault(key, new java.util.ArrayDeque<>()));
            running = liveTurns.get(key);
        }
        for (int i = 0; i < line.size(); i++) {
            send(line.get(i).emitter, queuedEvent(running == null ? "" : running.byName(), i));
        }
    }

    /** The stream a reply goes out on (a test records it instead). */
    SseEmitter newStream(long timeoutMs) {
        return new SseEmitter(timeoutMs);
    }

    private static StreamEventDto queuedEvent(String byName, int ahead) {
        return new StreamEventDto("queued", -1, "{\"by\":" + jsonString(byName) + ",\"ahead\":" + ahead + "}");
    }

    private static final com.fasterxml.jackson.databind.ObjectMapper JSON = new com.fasterxml.jackson.databind.ObjectMapper();

    private static String jsonString(String s) {
        try {
            return JSON.writeValueAsString(s == null ? "" : s);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            return "\"\"";
        }
    }

    /** Its turn: the slot is already this message's ({@code w.live}). */
    private void startQueued(String key, Waiting w, ChatSession session, Agent agent, AgentTurnCustomizer special) {
        try {
            Agent current = agentStore.find(agent.id()).orElseThrow(() -> new IllegalStateException("这个 Agent 已经不在了"));
            ChatSession now = store.findSession(session.id()).orElse(session);
            begin(now, current, special, key, w.live, w.request, w.emitter);
        } catch (RuntimeException | Error e) {
            release(key, w.live); // begin released it already if setup failed; a second time does nothing
            String why = e.getMessage() == null || e.getMessage().isBlank() ? "消息没能开始处理" : e.getMessage();
            log.info("agent {}: {}'s message in line couldn't start: {}", key, w.request.user(), why);
            unqueue(w, why);
        }
    }

    /** The message never ran and nothing of it was saved: the page gives the text back. */
    private void unqueue(Waiting w, String why) {
        send(w.emitter, new StreamEventDto("unqueued", -1, why));
        w.emitter.complete();
    }

    /** Takes {@code user}'s message out of the agent's line; false when they have none there. */
    private boolean withdraw(String key, String user, String why) {
        Waiting found = null;
        synchronized (turnLine) {
            java.util.Deque<Waiting> line = waiting.get(key);
            if (line != null) {
                found = line.stream().filter(w -> w.request.user().equals(user)).findFirst().orElse(null);
                if (found != null) {
                    line.remove(found);
                    if (line.isEmpty()) {
                        waiting.remove(key);
                    }
                }
            }
        }
        if (found == null) {
            return false;
        }
        unqueue(found, why);
        announce(key);
        return true;
    }

    /**
     * How long a reply's stream stays open: its own turn, after the {@code ahead} turns it waits for (each held to
     * the company's limit for a reply, or the configured stream timeout without one).
     */
    private long streamTimeoutMs(int ahead) {
        int minutes = settingsService == null ? 0 : settingsService.chatTurnMaxMinutes();
        long turn = minutes <= 0 ? sseTimeoutMs : Math.max(sseTimeoutMs, (minutes + 2) * 60_000L);
        return turn * (ahead + 1);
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
        // Where this turn is written for the other routers: set by attach() when the server has a live-turn table.
        private String sessionId;
        private String agentId = "";
        private String ownerNode;
        private String company;
        private com.superagent.core.chat.LiveTurnStore attachedTo;
        private final List<StreamEventDto> pending = new ArrayList<>();
        private long dbSeq;

        LiveTurn(String by, String byName, Instant startedAt) {
            this.by = by;
            this.byName = byName;
            this.startedAt = startedAt;
        }

        /** Publishes this turn to the company's live-turn table, so viewers on any router can follow it. */
        synchronized void attach(String sessionId, String agentId, String ownerNode, String company,
                                 com.superagent.core.chat.LiveTurnStore store) {
            this.sessionId = sessionId;
            this.agentId = agentId == null ? "" : agentId;
            this.ownerNode = ownerNode;
            this.company = company;
            try {
                store.start(new com.superagent.core.chat.LiveTurnRow(sessionId, this.agentId, ownerNode, by, byName,
                        com.superagent.core.chat.LiveTurnRow.RUNNING, "", null, startedAt, Instant.now()));
                this.attachedTo = store;
            } catch (RuntimeException e) {
                log.warn("could not publish live turn {} (viewers on other routers won't see it): {}", sessionId,
                        e.getMessage());
            }
        }

        /** Writes the events published since the last flush (and the text so far) to the table. */
        synchronized void flush(com.superagent.core.chat.LiveTurnStore store) {
            if (attachedTo == null || pending.isEmpty()) {
                return;
            }
            List<com.superagent.core.chat.LiveEventRow> rows = new ArrayList<>(pending.size());
            for (StreamEventDto e : pending) {
                rows.add(new com.superagent.core.chat.LiveEventRow(++dbSeq, e.type(), e.payload()));
            }
            pending.clear();
            String textNow = text.toString();
            String act = activity;
            try {
                TenantContext.run(company, () -> store.append(sessionId, rows, textNow, act, Instant.now()));
            } catch (RuntimeException e) {
                log.warn("could not write live turn events for {}: {}", sessionId, e.getMessage());
            }
        }

        /** The turn is over: writes what's left, then marks the row ended (kept a while for reconnects). */
        synchronized void finish(com.superagent.core.chat.LiveTurnStore store, String state) {
            if (attachedTo == null) {
                return;
            }
            flush(store);
            attachedTo = null;
            try {
                TenantContext.run(company, () -> store.finish(sessionId, state, Instant.now()));
            } catch (RuntimeException e) {
                log.warn("could not close live turn {}: {}", sessionId, e.getMessage());
            }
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
            appendMerged(events, event);
            appendMerged(pending, event);
            watchers.forEach(w -> deliver(w, event));
        }

        private static void appendMerged(List<StreamEventDto> list, StreamEventDto event) {
            StreamEventDto last = list.isEmpty() ? null : list.get(list.size() - 1);
            if (last != null && last.type().equals(event.type()) && event.payload() != null
                    && ("text".equals(event.type()) || "thinking".equals(event.type()))) {
                list.set(list.size() - 1, new StreamEventDto(last.type(), event.seq(),
                        (last.payload() == null ? "" : last.payload()) + event.payload()));
            } else {
                list.add(event);
            }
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
            pending.add(event);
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

    /** Whether a reply is running in this session right now (on this router or another). */
    public boolean sessionRunning(String sessionId) {
        ChatSession session = store.findSession(sessionId).orElse(null);
        return session != null && (liveTurn(session).isPresent() || remoteRunning(session).isPresent());
    }

    /** What every viewer of the session polls: is a turn running, whose, and its text so far. */
    public LiveTurnDto live(String sessionId) {
        ChatSession session = store.findSession(sessionId).orElseThrow(() -> new SessionNotFoundException(sessionId));
        String current = session.agentId() == null || session.agentId().isBlank()
                ? session.id() : currentSessionId(session.agentId());
        Optional<LiveTurn> local = liveTurn(session);
        if (local.isPresent()) {
            return local.get().toDto(current);
        }
        Optional<com.superagent.core.chat.LiveTurnRow> remote = remoteRunning(session);
        if (remote.isPresent()) {
            com.superagent.core.chat.LiveTurnRow r = remote.get();
            return new LiveTurnDto(true, r.userId(), r.byName(), r.startedAt(), r.text(), r.activity(), r.sessionId());
        }
        return new LiveTurnDto(false, null, null, null, null, null, current);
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
        SseEmitter watcher = newWatcher();
        Optional<LiveTurn> live = liveTurn(session);
        if (live.isPresent()) {
            live.get().watch(watcher, user);
            return watcher;
        }
        Optional<com.superagent.core.chat.LiveTurnRow> remote = remoteRunning(session);
        if (remote.isPresent() && TenantContext.current().isPresent()) {
            watchRemote(remote.get(), session.agentId(), TenantContext.current().get(), user, watcher);
            return watcher;
        }
        send(watcher, new StreamEventDto("idle", -1, null));
        watcher.complete();
        return watcher;
    }

    /** The emitter a live viewer's stream is opened on (tests record what it is sent). */
    SseEmitter newWatcher() {
        return new SseEmitter(sseTimeoutMs);
    }

    /** Someone left or was removed from the agent: a turn they're watching stops reaching them at once. */
    public void stopWatching(String agentId, String user) {
        LiveTurn live = agentId == null ? null : liveTurns.get(agentId);
        if (live != null && user != null) {
            live.drop(user);
        }
        if (agentId != null && user != null) {
            remoteWatchers.values().forEach(list -> list.stream()
                    .filter(w -> agentId.equals(w.agentId) && user.equals(w.user))
                    .forEach(this::finishRemote));
        }
    }

    private String nodeId() {
        return clusterNode == null ? "local" : clusterNode.nodeId();
    }

    /** The turn running in another router for the agent (or session): read from the company's live-turn table. */
    private Optional<com.superagent.core.chat.LiveTurnRow> remoteRunning(ChatSession session) {
        if (liveStore == null || TenantContext.current().isEmpty()) {
            return Optional.empty();
        }
        try {
            String agentId = session.agentId();
            Optional<com.superagent.core.chat.LiveTurnRow> row = agentId == null || agentId.isBlank()
                    ? liveStore.runningBySession(session.id(), Instant.now())
                    : liveStore.runningByAgent(agentId, Instant.now());
            // A running row of our own without a local turn is one a restarted node left behind.
            return row.filter(r -> !nodeId().equals(r.ownerNode()));
        } catch (RuntimeException e) {
            log.debug("could not read the live turn: {}", e.getMessage());
            return Optional.empty();
        }
    }

    /** A turn running on another router (fresh), for the one-turn-at-a-time check before a new turn starts. */
    private com.superagent.core.chat.LiveTurnRow runningElsewhere(String agentId, String sessionId) {
        if (liveStore == null || TenantContext.current().isEmpty()) {
            return null;
        }
        try {
            com.superagent.core.chat.LiveTurnRow row = agentId != null
                    ? liveStore.runningByAgent(agentId, Instant.now()).orElse(null)
                    : liveStore.runningBySession(sessionId, Instant.now()).orElse(null);
            return row == null || nodeId().equals(row.ownerNode()) ? null : row;
        } catch (RuntimeException e) {
            log.debug("could not check other routers for a running turn: {}", e.getMessage());
            return null;
        }
    }

    /** A watcher on a turn another router runs: follows the live-event table until the turn ends. */
    private static final class RemoteWatcher {
        final String company;
        final String sessionId;
        final String agentId;
        final String user;
        final SseEmitter emitter;
        long lastSeq;
        volatile boolean done;

        RemoteWatcher(String company, String sessionId, String agentId, String user, SseEmitter emitter) {
            this.company = company;
            this.sessionId = sessionId;
            this.agentId = agentId;
            this.user = user;
            this.emitter = emitter;
        }
    }

    private void watchRemote(com.superagent.core.chat.LiveTurnRow row, String agentId, String company, String user,
                             SseEmitter emitter) {
        RemoteWatcher watcher = new RemoteWatcher(company, row.sessionId(), agentId, user, emitter);
        remoteWatchers.computeIfAbsent(company + "|" + row.sessionId(), k -> new CopyOnWriteArrayList<>()).add(watcher);
        Runnable drop = () -> removeRemote(watcher);
        emitter.onCompletion(drop);
        emitter.onTimeout(drop);
        emitter.onError(e -> drop.run());
        liveTicker.execute(() -> tickWatcher(watcher));
    }

    private void removeRemote(RemoteWatcher watcher) {
        watcher.done = true;
        remoteWatchers.computeIfPresent(watcher.company + "|" + watcher.sessionId, (k, list) -> {
            list.remove(watcher);
            return list.isEmpty() ? null : list;
        });
    }

    private void finishRemote(RemoteWatcher watcher) {
        if (watcher.done) {
            return;
        }
        removeRemote(watcher);
        try {
            watcher.emitter.complete();
        } catch (RuntimeException ignored) {
            // already completed
        }
    }

    /** Replays what the watcher hasn't seen and, once the turn is over and nothing is left, closes its stream. */
    private void tickWatcher(RemoteWatcher watcher) {
        if (watcher.done || liveStore == null) {
            return;
        }
        TenantContext.run(watcher.company, () -> {
            try {
                boolean running = drainRemote(watcher);
                if (!running) {
                    // The turn's last write may have landed between the event read and the state read.
                    running = drainRemote(watcher);
                    if (!running) {
                        finishRemote(watcher);
                    }
                }
            } catch (RuntimeException e) {
                log.debug("live watcher read failed: {}", e.getMessage());
            }
        });
    }

    /** Sends the events after the watcher's last one; whether the turn is still running. */
    private boolean drainRemote(RemoteWatcher watcher) {
        for (com.superagent.core.chat.LiveEventRow e : liveStore.eventsAfter(watcher.sessionId, watcher.lastSeq)) {
            if (watcher.done) {
                return false;
            }
            send(watcher.emitter, new StreamEventDto(e.type(), e.seq(), e.payload()));
            watcher.lastSeq = e.seq();
        }
        return liveStore.runningBySession(watcher.sessionId, Instant.now()).isPresent();
    }

    private void tickRemoteWatchers() {
        remoteWatchers.values().forEach(list -> list.forEach(this::tickWatcher));
    }

    /** Flushes local turns to the live-turn table and reads remote ones; runs every 200 ms while the server is up. */
    private void liveTick() {
        try {
            if (liveStore != null) {
                for (LiveTurn live : liveTurns.values()) {
                    live.flush(liveStore);
                }
            }
            if (!remoteWatchers.isEmpty()) {
                tickRemoteWatchers();
            }
        } catch (RuntimeException e) {
            log.debug("live tick failed: {}", e.getMessage());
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
        if (lifecycleRunning) {
            return;
        }
        lifecycleRunning = true;
        if (liveStore != null) {
            liveTicker.scheduleWithFixedDelay(this::liveTick, 200, 200, java.util.concurrent.TimeUnit.MILLISECONDS);
            if (liveNotifier != null) {
                try {
                    // A write on any router wakes the remote watchers at once; the ticker polls if no wake comes.
                    liveListening = liveNotifier.listen(sessionId ->
                            liveTicker.execute(this::tickRemoteWatchers));
                } catch (RuntimeException e) {
                    log.warn("live turn notifications unavailable (watchers will poll): {}", e.getMessage());
                }
            }
        }
    }

    @Override
    public void stop() {
        lifecycleRunning = false;
        shuttingDown = true;
        List<Waiting> dropped = new ArrayList<>();
        synchronized (turnLine) {
            waiting.values().forEach(dropped::addAll);
            waiting.clear();
        }
        dropped.forEach(w -> unqueue(w, "服务正在重启，这条排队的消息没有发出，请稍后重发"));
        if (liveListening != null) {
            try {
                liveListening.close();
            } catch (Exception ignored) {
                // closing on the way down
            }
            liveListening = null;
        }
        // Replies in progress get the grace period to finish on their own; new ones are refused already.
        awaitRuns(System.currentTimeMillis() + Math.max(0, shutdownGrace.toMillis()));
        int cut = liveTurns.size();
        liveTurns.values().forEach(LiveTurn::interrupt);
        activeRuns.values().forEach(Cancellation::cancel);
        if (cut > 0) {
            log.info("shutdown: {} reply(ies) still running after {}; interrupted", cut, shutdownGrace);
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
        liveTicker.shutdownNow();
        remoteWatchers.values().forEach(list -> list.forEach(this::finishRemote));
    }

    /** Waits until every reply being run here ends, or the deadline passes. */
    private void awaitRuns(long deadline) {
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

    /** After the node starts draining (ClusterNodeService), before tasks wind down and the web server waits. */
    @Override
    public int getPhase() {
        return Integer.MAX_VALUE - 1;
    }
}
