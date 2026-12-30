package com.superagent.task;

import com.superagent.api.ApiPaths;
import com.superagent.api.chat.ImageUploadDto;
import com.superagent.api.chat.MessageDto;
import com.superagent.api.task.CreateTaskRequest;
import com.superagent.api.task.TaskDetailDto;
import com.superagent.api.task.TaskDto;
import com.superagent.api.task.RequirementRef;
import com.superagent.api.task.TaskEventDto;
import com.superagent.api.task.TaskPageDto;
import com.superagent.api.task.TaskStatsDto;
import com.superagent.api.task.TaskPhaseDto;
import com.superagent.core.error.ConflictException;
import com.superagent.core.error.ForbiddenException;
import com.superagent.core.error.NotFoundException;
import com.superagent.core.project.ProjectRepo;
import com.superagent.core.requirement.RequirementSource;
import com.superagent.core.chat.AgentEvent;
import com.superagent.core.chat.AgentEventSink;
import com.superagent.core.chat.AgentEventType;
import com.superagent.core.chat.AgentRunRequest;
import com.superagent.core.chat.AgentRunner;
import com.superagent.core.chat.AgentType;
import com.superagent.core.chat.Cancellation;
import com.superagent.core.chat.ChatMessage;
import com.superagent.core.chat.ChatStore;
import com.superagent.core.chat.ImageAttachment;
import com.superagent.core.chat.MessageRole;
import com.superagent.core.link.LinkContent;
import com.superagent.core.link.LinkReader;
import com.superagent.core.link.LinkUrls;
import com.superagent.core.link.UnreadableLinkException;
import com.superagent.core.link.UnreadableMaterialsException;
import com.superagent.core.notice.NoticeEvents;
import com.superagent.core.task.AssigneeType;
import com.superagent.core.task.HumanTaskState;
import com.superagent.core.task.MergeState;
import com.superagent.core.task.Task;
import com.superagent.core.tenant.CompanyStarted;
import com.superagent.core.tenant.TenantContext;
import com.superagent.platform.provider.CredentialService;
import com.superagent.core.task.TaskAgentStore;
import com.superagent.core.task.TaskKind;
import com.superagent.core.task.TaskPhaseStore;
import com.superagent.core.task.TaskRunState;
import com.superagent.core.task.TaskRunStateStore;
import com.superagent.core.task.TaskSource;
import com.superagent.core.task.TaskStatus;
import com.superagent.core.task.TaskStore;
import jakarta.annotation.PreDestroy;
import com.superagent.files.FileService;
import com.superagent.platform.tenant.QuotaService;
import com.superagent.skills.SkillService;
import com.superagent.runtime.attachment.ImageAttachmentStore;
import com.superagent.core.connector.McpServerSpec;
import com.superagent.runtime.mcp.McpGrants;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Runs document-driven tasks: understand the brief, execute it, pause for
 * confirmation if the model flags a blocking decision, and settle at a terminal
 * status. Execution happens on a background daemon pool (tasks run for minutes to
 * hours), so the detail view follows along by polling the persisted event stream
 * rather than holding a live connection.
 *
 * <p>The execution stream and steering messages are stored in the shared agent-run
 * tables via {@link ChatStore}, keyed by the task id — the same id passed to the
 * agent as its session id, so a resume turn continues the same conversation.
 */
@Service
public class TaskService implements TaskRecovery, com.superagent.core.process.RunAdoption {

    private static final Logger log = LoggerFactory.getLogger(TaskService.class);

    /** The model emits this marker (per the wrapped brief) when it needs the user to decide before continuing. */
    static final String CONFIRM_MARKER = "NEEDS_CONFIRMATION";

    private final TaskStore tasks;
    private final TaskPhaseStore phaseStore;
    private final TaskRunStateStore runStates;
    private final ChatStore runStore;
    private final Map<AgentType, AgentRunner> runners = new EnumMap<>(AgentType.class);
    private final Map<String, Cancellation> activeRuns = new ConcurrentHashMap<>();
    /** The company each active run belongs to, so shutdown (on Spring's thread) can mark it in the right tenant. */
    private final Map<String, String> activeCompanies = new ConcurrentHashMap<>();
    /** Set once the server starts shutting down: nothing new starts, and a cut-short run keeps its RUNNING status. */
    private volatile boolean shuttingDown;
    /** Runs a shutdown cut short: their settle is skipped, so the task stays RUNNING for the restart to pick up. */
    private final Set<String> interruptedByShutdown = ConcurrentHashMap.newKeySet();
    /**
     * Images attached to a steering message, handed to the next turn this task runs (the one that
     * carries that message) and then dropped, so later phase turns don't re-send them. A side
     * channel rather than a parameter because a steering message can wait in the queue and then
     * enter any of the run flows; after a restart it is rebuilt from the stored message.
     */
    private final Map<String, List<ImageAttachment>> nextTurnImages = new ConcurrentHashMap<>();
    /** Each task's latest final reply, so the "finished" to-do item can say what came out of it. */
    private final Map<String, String> lastReply = new ConcurrentHashMap<>();
    private final ImageAttachmentStore images;
    private final FileService files;
    private final ExecutorService executor = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "task-run");
        t.setDaemon(true);
        return t;
    });

    private final Path workspaceRoot;
    private final String defaultModel;
    private final List<String> allowedTools;
    private final boolean skipPermissions;
    private final String defaultOwner;
    private final McpGrants mcpGrants;   // null = task runs get no SuperAgent tools (files, skills)
    private com.superagent.runtime.mcp.McpToolCatalog toolCatalog; // null in tests: the static lists apply

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setToolCatalog(com.superagent.runtime.mcp.McpToolCatalog toolCatalog) {
        this.toolCatalog = toolCatalog;
    }
    private final SkillService skills;   // null = tasks run without skills (tests)
    private final TaskAgentStore taskAgents;   // null = task→agent links not recorded (tests)
    private CredentialService credentials;     // null in tests: runs use the server's environment
    private com.superagent.platform.provider.ManagedRunFactory managedRuns;
    private com.superagent.platform.provider.CliKeyPolicy cliKeyPolicy; // null in tests: no refusal
    private com.superagent.core.gateway.ModelRunLeaseService modelRunLeases;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setCredentials(CredentialService credentials) {
        this.credentials = credentials;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setManagedRuns(com.superagent.platform.provider.ManagedRunFactory managedRuns) {
        this.managedRuns = managedRuns;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setCliKeyPolicy(com.superagent.platform.provider.CliKeyPolicy cliKeyPolicy) {
        this.cliKeyPolicy = cliKeyPolicy;
    }

    // --- taking a turn back after a restart ---

    private com.superagent.core.task.TaskTurnRunStore turnRuns; // null: turns aren't kept, none is taken back
    /** Task turns whose CLI runs on a Worker now, by task: what a shutdown leaves running there. */
    private final Map<String, com.superagent.core.task.TaskTurnRun> onWorkers = new ConcurrentHashMap<>();
    /** Turns let go as the server went down: their CLI goes on on its Worker; nothing they say now is kept here. */
    private final Set<String> detached = ConcurrentHashMap.newKeySet();

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setTurnRuns(com.superagent.core.task.TaskTurnRunStore turnRuns) {
        this.turnRuns = turnRuns;
    }

    private volatile com.superagent.core.process.ProcessLauncher launcher; // tests; else where every process goes

    void setLauncher(com.superagent.core.process.ProcessLauncher launcher) {
        this.launcher = launcher;
    }

    private com.superagent.core.process.ProcessLauncher launcher() {
        com.superagent.core.process.ProcessLauncher l = launcher;
        return l != null ? l : com.superagent.runtime.process.Processes.launcher();
    }

    /** A Worker that kept a run of a turn kept here asks whether it's wanted back: it is, its turn is picked up again. */
    @Override
    public boolean wanted(String key) {
        return turnRuns != null && turnRuns.findByKey(key).isPresent();
    }

    /** The Worker a task's workspace is on; null when it's on no Worker. */
    private static String workerOf(Task task) {
        if (task.workspaceDir() == null || task.workspaceDir().isBlank()) {
            return null;
        }
        com.superagent.core.workspace.WorkspaceRef ref = com.superagent.core.workspace.WorkspaceRef.of(task.workspaceDir());
        return ref.isLocal() ? null : ref.worker();
    }

    /**
     * The turn kept for {@code task} from before a restart, if this one is the same (its step, its conversation, its
     * Worker) and its CLI is still held there: then this turn takes that process back. Any other kept turn is over: its
     * process, if held, is ended.
     */
    private com.superagent.core.task.TaskTurnRun takeBack(Task task, String step, String session) {
        if (turnRuns == null || onWorkers.containsKey(task.id())) {
            return null;
        }
        com.superagent.core.task.TaskTurnRun prior = turnRuns.find(task.id()).orElse(null);
        if (prior == null) {
            return null;
        }
        com.superagent.core.process.ProcessLauncher launcher = launcher();
        if (prior.worker().equals(workerOf(task)) && java.util.Objects.equals(step, prior.step())
                && java.util.Objects.equals(session, prior.sessionId()) && launcher.holds(prior.worker(), prior.runKey())) {
            log.info("task {}: taking back its turn still running on Worker {} ({})", task.id(), prior.worker(), prior.runKey());
            return prior;
        }
        launcher.discard(prior.worker(), prior.runKey());
        turnRuns.delete(task.id());
        return null;
    }

    /**
     * The server is going down: each task turn running on a Worker is left running there, to be taken back by the next
     * start, rather than waited for or ended. Returns those tasks.
     */
    Set<String> leaveOnWorkers() {
        Set<String> left = new java.util.HashSet<>();
        onWorkers.forEach((id, run) -> {
            String company = activeCompanies.get(id);
            Runnable leave = () -> {
                markInterrupted(id);
                detached.add(id);
                runStore.appendEvent(AgentEvent.of(id, Long.MAX_VALUE, AgentEventType.SYSTEM,
                        "服务重启：这一轮在执行机器上接着跑，服务启动后接回（不计入重试次数）。"));
                launcher().release(run.worker(), run.runKey());
            };
            if (company != null) {
                TenantContext.run(company, leave);
            } else {
                leave.run();
            }
            left.add(id);
        });
        if (!left.isEmpty()) {
            log.info("shutdown: left {} task turn(s) running on their Workers, to take back after the restart: {}", left.size(), left);
        }
        return left;
    }

    /**
     * A Worker refuses a run key it has seen, and a message can run more than one turn (a verify round after a reply),
     * so each fresh start gets its own key; only a taken-back turn keeps the old one.
     */
    private static String freshRunKey(String messageId) {
        return messageId + "-" + java.util.UUID.randomUUID().toString().substring(0, 8);
    }

    /** Keeps {@code task}'s turn as running under {@code runKey} on {@code worker}; nothing when it isn't on one. */
    private void keepTurn(Task task, String messageId, String runKey, String worker, String step, String session,
                          String mcpHash, String gatewayHash) {
        if (runKey == null) {
            return;
        }
        com.superagent.core.task.TaskTurnRun run = new com.superagent.core.task.TaskTurnRun(task.id(), messageId, runKey,
                worker, step, session, mcpHash, gatewayHash, Instant.now());
        turnRuns.save(run);
        onWorkers.put(task.id(), run);
    }

    /** The highest seq of the events kept under {@code messageId}: what a turn taken back has already said. */
    private long lastSeq(String taskId, String messageId) {
        return runStore.listEvents(taskId).stream()
                .filter(e -> messageId.equals(e.messageId()) && e.seq() != Long.MAX_VALUE)
                .mapToLong(AgentEvent::seq).max().orElse(-1);
    }



    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setModelRunLeases(com.superagent.core.gateway.ModelRunLeaseService modelRunLeases) {
        this.modelRunLeases = modelRunLeases;
    }

    private com.superagent.core.proxyconfirm.ProxyConfirmGate proxyConfirmGate; // null in tests: nothing is confirmed for anyone

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setProxyConfirmGate(com.superagent.core.proxyconfirm.ProxyConfirmGate gate) {
        this.proxyConfirmGate = gate;
    }

    /** The project an agent sits in, if any (rules for "confirm for me" can be set per project). */
    String projectOfAgent(String agentId) {
        return projects == null ? null : projects.projectOfAgent(agentId).orElse(null);
    }

    /** What an agent asks before it makes a task without the user's reply (see {@link TaskMcpTools}): the record id, or null. */
    public String proxyConfirmed(String owner, String projectId, com.superagent.core.proxyconfirm.ConfirmType type,
                                 String object, java.util.Map<String, Object> facts) {
        if (proxyConfirmGate == null) {
            return null;
        }
        var d = proxyConfirmGate.decide(owner, projectId, type, "task", object, facts);
        return d.confirmed() ? d.recordId() : null;
    }

    /** Whether {@code recordId} is a live confirmation of exactly this type for a task titled {@code title}. */
    boolean proxyClaimable(String owner, String recordId, com.superagent.core.proxyconfirm.ConfirmType type, String title) {
        return proxyConfirmGate != null && proxyConfirmGate.claimable(owner, recordId, title).filter(type::equals).isPresent();
    }

    void proxyConfirmCreated(String owner, String recordId, String taskId) {
        if (proxyConfirmGate != null && recordId != null) {
            proxyConfirmGate.attach(owner, recordId, taskId);
        }
    }

    private com.superagent.platform.connector.ConnectorService connectors; // null in tests: no company connectors

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setConnectors(com.superagent.platform.connector.ConnectorService connectors) {
        this.connectors = connectors;
    }
    private com.superagent.core.task.TaskDoers doers; // null in tests: a task runs as no one in particular
    private com.superagent.core.usage.UsageRecorder usage; // null in tests: tokens aren't kept

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setUsageRecorder(com.superagent.core.usage.UsageRecorder usage) {
        this.usage = usage;
    }
    private com.superagent.core.task.TaskModelSelector selector; // null in tests: tasks run on the model they were given
    private com.superagent.core.task.TaskModelChoiceStore choices; // null in tests: decisions aren't kept
    private com.superagent.core.timing.TurnTimingStore timings; // null in tests: timings aren't kept
    private com.superagent.core.observability.SpanRecorder observability; // null in tests: nothing is recorded
    private com.superagent.core.observability.ObsExperimentStore experimentStore; // null in tests / experiments off

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setExperimentStore(com.superagent.core.observability.ObsExperimentStore experimentStore) {
        this.experimentStore = experimentStore;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setTimings(com.superagent.core.timing.TurnTimingStore timings) {
        this.timings = timings;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setObservability(com.superagent.core.observability.SpanRecorder observability) {
        this.observability = observability;
    }

    private com.superagent.core.project.ProjectAccess projects; // null in tests: no projects

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setRequirementLinks(com.superagent.core.requirement.RequirementTaskLinks requirementLinks) {
        this.requirementLinks = requirementLinks;
    }

    private com.superagent.core.requirement.RequirementTaskLinks requirementLinks; // null in tests: no requirements

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setProjects(com.superagent.core.project.ProjectAccess projects) {
        this.projects = projects;
        access.useProjects(projects);
    }

    // Who may view, use and manage which task: the task's own facts, then the company's permissions.
    private TaskPermissions access;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setPermissions(com.superagent.permission.PermissionService permissions,
                        com.superagent.permission.SubjectResolver subjects) {
        access.useEngine(permissions, subjects);
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setModelSelection(com.superagent.core.task.TaskModelSelector selector,
                           com.superagent.core.task.TaskModelChoiceStore choices) {
        this.selector = selector;
        this.choices = choices;
    }

    /**
     * Wakes the scheduler, which admits new tasks in the background (choosing their model first). Null until a
     * {@link TaskScheduler} takes over (tests): then a new task is admitted at once, as before.
     */
    private volatile Runnable wakeScheduler;
    /** Tasks handed to admission (being judged, or queued for a session), so a sweep doesn't take them twice. */
    // task id -> its company: each company's sweep only forgets its own (the others' tasks aren't in its list).
    private final Map<String, String> admitted = new ConcurrentHashMap<>();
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

    /** Links in a new task's materials checked before it is created; more than this are left to the run. */
    private static final int MATERIAL_LINKS = 8;
    private static final java.time.Duration MATERIAL_WAIT = java.time.Duration.ofSeconds(90);
    private LinkReader linkReader; // null in tests: materials aren't checked

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void useLinkReader(LinkReader linkReader) {
        this.linkReader = linkReader;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setDoers(com.superagent.core.task.TaskDoers doers) {
        this.doers = doers;
    }
    private com.superagent.platform.provider.ProviderService providers; // null in tests: no model fallback

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setProviders(com.superagent.platform.provider.ProviderService providers) {
        this.providers = providers;
    }
    private com.superagent.core.task.TaskLinkStore links; // null in tests: no subtasks or follow-ups
    private com.superagent.core.task.TaskTagStore tagStore; // null in tests: no tags
    private com.superagent.platform.settings.SettingsService settings; // null in tests: the default limits
    private PluginSettings pluginSettings; // null in tests: every plugin setting at its default
    private PluginAvailability pluginAvailability; // null in tests: every plugin is on

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setPluginSettings(PluginSettings pluginSettings) {
        this.pluginSettings = pluginSettings;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setPluginAvailability(PluginAvailability pluginAvailability) {
        this.pluginAvailability = pluginAvailability;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setLinks(com.superagent.core.task.TaskLinkStore links) {
        this.links = links;
        access.useLinks(links);
    }

    private TaskDependencies dependencies; // null in tests: tasks never wait for one another

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setDependencies(com.superagent.core.task.TaskDependencyStore store) {
        this.dependencies = new TaskDependencies(store, events);
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setTagStore(com.superagent.core.task.TaskTagStore tagStore) {
        this.tagStore = tagStore;
    }

    private com.superagent.core.file.FileUses fileUses; // null in tests: no materials counted as fetched

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setFileUses(com.superagent.core.file.FileUses fileUses) {
        this.fileUses = fileUses;
    }

    private com.superagent.core.task.TaskNoteStore noteStore; // null in tests: none handed in

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setNoteStore(com.superagent.core.task.TaskNoteStore noteStore) {
        this.noteStore = noteStore;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setSettings(com.superagent.platform.settings.SettingsService settings) {
        this.settings = settings;
    }

    private com.superagent.core.writing.StyleGuideSource styleGuide; // null = no document standard (tests)

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setStyleGuide(com.superagent.core.writing.StyleGuideSource styleGuide) {
        this.styleGuide = styleGuide;
    }

    private final ApplicationEventPublisher events;   // null = no to-do items (tests)
    /** Built-in flows by task kind (coding today): they run the task step by step and judge each step themselves. */
    private final Map<String, com.superagent.plugin.api.TaskHarness> harnesses = new HashMap<>();

    /** Kinds that split their work into subtasks (a plugin's SubtaskKind): the scheduler knows only that they do. */
    private final Map<String, com.superagent.plugin.api.SubtaskKind> splitters = new HashMap<>();

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setSubtaskKinds(List<com.superagent.plugin.api.SubtaskKind> list) {
        list.forEach(k -> splitters.put(k.kind(), k));
    }

    /** The kind's way of splitting its work, when it does (null: it doesn't). */
    private com.superagent.plugin.api.SubtaskKind splitter(Task t) {
        return t == null || t.flow() == null ? null : splitters.get(t.flow());
    }

    private boolean splits(Task t) {
        return splitter(t) != null;
    }

    private com.superagent.plugin.api.SubtaskKind.Limits limits(Task t) {
        com.superagent.plugin.api.SubtaskKind k = splitter(t);
        return k == null ? new com.superagent.plugin.api.SubtaskKind.Limits(0, 0)
                : k.limits(key -> pluginSettings == null ? null : pluginSettings.value(k.kind(), key));
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setHarnesses(List<com.superagent.plugin.api.TaskHarness> list) {
        list.forEach(h -> harnesses.put(h.kind(), h));
    }

    // Session reuse + per-owner parallelism. All pool/queue access is under schedulerLock.
    private final TaskSessionPool pool;
    private final Object schedulerLock = new Object();
    private final Map<String, Deque<QueuedRun>> queues = new HashMap<>();

    /**
     * A task run waiting for a free session. {@code sessionId} pins a steering run to the
     * task's own session (null = any session, for a task's first run).
     */
    /** {@code sessionId} pins the run to the task's own conversation; with {@code wrapBrief} too it picks up where it stopped. */
    private record QueuedRun(String taskId, String prompt, boolean wrapBrief, String sessionId) {
    }

    private com.superagent.core.memory.TaskMemoryHook memoryHook; // null: task memory stays with the task
    private com.superagent.core.memory.MemoryFactStore memoryFacts; // null in tests: no task memory to read

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setMemoryFacts(com.superagent.core.memory.MemoryFactStore memoryFacts) {
        this.memoryFacts = memoryFacts;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setMemoryHook(com.superagent.core.memory.TaskMemoryHook memoryHook) {
        this.memoryHook = memoryHook;
    }

    public TaskService(
            TaskStore tasks,
            TaskPhaseStore phaseStore,
            TaskRunStateStore runStates,
            ChatStore runStore,
            List<AgentRunner> agentRunners,
            ImageAttachmentStore images,
            @Value("${superagent.task.workspace-dir:./data/tasks}") String workspaceDir,
            @Value("${superagent.agent.default-model:}") String defaultModel,
            @Value("${superagent.task.allowed-tools:}") String allowedTools,
            @Value("${superagent.task.skip-permissions:false}") boolean skipPermissions,
            @Value("${superagent.task.max-parallel:50}") int maxParallel,
            @Value("${superagent.task.default-owner:local}") String defaultOwner,
            McpGrants mcpGrants,
            SkillService skills,
            TaskAgentStore taskAgents,
            ApplicationEventPublisher events,
            FileService files) {
        this.tasks = tasks;
        this.access = new TaskPermissions(tasks);
        this.phaseStore = phaseStore;
        this.runStates = runStates;
        this.runStore = runStore;
        this.images = images;
        for (AgentRunner runner : agentRunners) {
            this.runners.put(runner.type(), runner);
        }
        this.workspaceRoot = Path.of(workspaceDir).toAbsolutePath().normalize();
        this.defaultModel = defaultModel == null || defaultModel.isBlank() ? null : defaultModel.trim();
        this.allowedTools = parseTools(allowedTools);
        this.skipPermissions = skipPermissions;
        this.defaultOwner = defaultOwner;
        this.mcpGrants = mcpGrants != null && mcpGrants.available() ? mcpGrants : null;
        this.skills = skills;
        this.taskAgents = taskAgents;
        this.events = events;
        this.files = files;
        this.pool = new TaskSessionPool(maxParallel, workspaceRoot);
        if (skipPermissions) {
            log.warn("superagent.task.skip-permissions=true: tasks run the agent WITHOUT tool-permission prompts "
                    + "(arbitrary file/command execution). Only enable this inside a real isolation boundary "
                    + "(per-task container/VM, no host credentials, restricted network).");
        }
        log.info("TaskService ready: runners={}, workspaceRoot={}, allowedTools={}, skipPermissions={}, maxParallel/owner={}",
                runners.keySet(), workspaceRoot, this.allowedTools, skipPermissions, maxParallel);
    }

    /**
     * The pool lives in memory, so without this every restart would start empty and the next task would mint a new
     * session even though finished tasks left reusable ones on disk. Per workspace only the conversation its latest
     * task ran in comes back (older ones were left behind on purpose). Sessions of tasks waiting on a confirmation stay
     * reserved for them; sessions of RUNNING tasks are left to the watchdog, which resumes those tasks on them.
     */
    @EventListener(CompanyStarted.class)
    void restoreSessions() {
        List<Task> all = tasks.listTasks().stream().filter(t -> t.workspaceDir() != null).toList();
        Set<String> busyWorkspaces = new java.util.HashSet<>();
        all.stream().filter(t -> t.status() == TaskStatus.RUNNING || holdsSession(t.status()))
                .forEach(t -> busyWorkspaces.add(t.workspaceDir()));
        Map<String, Task> latest = new HashMap<>();
        all.stream().filter(t -> !busyWorkspaces.contains(t.workspaceDir()))
                .forEach(t -> latest.merge(t.workspaceDir(), t, (a, b) -> a.updatedAt().isAfter(b.updatedAt()) ? a : b));
        synchronized (schedulerLock) {
            latest.values().forEach(t -> pool.restore(t.createdBy(), t.agentType(), boundSessionId(t), t.workspaceDir(),
                    t.model(), null));
            for (Task t : all) {
                if (holdsSession(t.status())) {
                    pool.restore(t.createdBy(), t.agentType(), boundSessionId(t), t.workspaceDir(), t.model(), t.id());
                }
            }
        }
        if (!latest.isEmpty()) {
            log.info("restored {} idle task session(s)", latest.size());
        }
        requeueWaitingSteering(all);
    }

    /**
     * A steering message that was waiting for its session when the process stopped: the queue
     * lived in memory, so without this the task would sit at PENDING forever. The message is
     * already stored, so it is re-queued from there and dispatched.
     */
    private void requeueWaitingSteering(List<Task> started) {
        Set<String> owners = new java.util.HashSet<>();
        synchronized (schedulerLock) {
            for (Task t : started) {
                if (t.status() != TaskStatus.PENDING) {
                    continue;
                }
                ChatMessage last = lastUserMessage(t.id());
                if (last == null) {
                    tasks.save(t.withStatus(TaskStatus.STOPPED)); // nothing to resume with
                    continue;
                }
                List<ImageAttachment> attached = images.list(t.id(), last.id());
                if (!attached.isEmpty()) {
                    nextTurnImages.put(t.id(), attached);
                }
                String content = agentPrompt(last.content(), attached);
                queues.computeIfAbsent(t.createdBy(), k -> new ArrayDeque<>())
                        .addLast(new QueuedRun(t.id(), content, false, boundSessionId(t)));
                owners.add(t.createdBy());
                log.info("re-queued waiting steering message for task {}", t.id());
            }
        }
        owners.forEach(this::tryDispatch);
        // New tasks still waiting for their first session: the scheduler takes them up once it starts.
    }

    private ChatMessage lastUserMessage(String taskId) {
        List<ChatMessage> messages = runStore.listMessages(taskId);
        for (int i = messages.size() - 1; i >= 0; i--) {
            if (messages.get(i).role() == MessageRole.USER) {
                return messages.get(i);
            }
        }
        return null;
    }

    /** Agent CLIs that can actually run a task here (have a runner). */
    public Set<AgentType> runnableAgents() {
        return Set.copyOf(runners.keySet());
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

    // --- queries ---

    // Every entry point takes the user it acts for: a task is visible only to the user it belongs to
    // (whoever created it — directly, or through their agents, SuperAgent or automations). Someone else's
    // task reads as "not found", so ids can't be probed.

    /** The user's live tasks, newest first (a complex task's subtasks are listed under it, not here). */
    public List<TaskDto> list(String owner) {
        Views v = views();
        return owned(owner).filter(t -> !v.isChild(t.id())).map(t -> toListDto(t, v)).toList();
    }

    /** The tasks this agent set off (via its chat MCP tools), newest first, each with the reply that did; excludes deleted. */
    public List<TaskDto> listForAgent(String agentId) {
        if (taskAgents == null) {
            return List.of();
        }
        List<TaskDto> out = new ArrayList<>();
        for (com.superagent.core.task.TaskOrigin o : taskAgents.originsForAgent(agentId)) {
            tasks.findTask(o.taskId()).filter(t -> t.status() != TaskStatus.DELETED).ifPresent(t ->
                    out.add(toDto(t, t.workspaceDir() == null ? null : deriveSessionId(t), o.messageId(), views(), false)));
        }
        return out;
    }

    private java.util.stream.Stream<Task> owned(String owner) {
        return tasks.listTasks().stream()
                .filter(t -> t.status() != TaskStatus.DELETED && t.createdBy() != null && t.createdBy().equals(owner))
                .filter(t -> access.permits(owner, t, TaskPermissions.VIEW))
                .sorted(Comparator.comparing(Task::createdAt).reversed());
    }

    /** The source filter for the Work list: everything the user started, but not what their automations started. */
    public static final String NOT_AUTOMATION = "!automation";

    /**
     * One page of the user's list, newest first; a page past the end is clamped to the last one.
     * {@code status}: null/all, "active" (pending or running), or one task status (e.g. needs_confirmation).
     */
    public TaskPageDto page(String owner, String status, int page, int size) {
        return page(owner, status, null, null, null, page, size);
    }

    public TaskPageDto page(String owner, String status, String tag, String agentId, String source, int page, int size) {
        return page(owner, status, tag, agentId, source, null, page, size);
    }

    /**
     * As {@link #page(String, String, int, int)}, narrowed to a topic {@code tag}, the agent the tasks ran as and where
     * they came from (each null = any). Subtasks aren't listed; their cost counts towards their complex task.
     */
    public TaskPageDto page(String owner, String status, String tag, String agentId, String source, String projectId,
                            int page, int size) {
        return page(owner, status, tag, agentId, source, projectId, null, page, size);
    }

    /** As above, also keeping only tasks whose title contains {@code q} (case-insensitive; null/blank = all). */
    public TaskPageDto page(String owner, String status, String tag, String agentId, String source, String projectId,
                            String q, int page, int size) {
        int pageSize = Math.max(1, Math.min(size, 100));
        Views v = views();
        // A project shows every task made in it, whoever started it; otherwise the user's own.
        java.util.stream.Stream<Task> base = projectId == null || projectId.isBlank() || projects == null ? owned(owner)
                : projects.itemsInProject(projectId, com.superagent.core.project.ProjectItemKind.TASK, owner).stream()
                .map(tasks::findTask).flatMap(java.util.Optional::stream).filter(t -> t.status() != TaskStatus.DELETED)
                .filter(t -> access.permits(owner, t, TaskPermissions.VIEW))
                .sorted(Comparator.comparing(Task::createdAt).reversed());
        List<Task> live = base.filter(t -> !v.isChild(t.id()) && matches(t, status))
                .filter(t -> tag == null || tag.isBlank() || v.tags(t.id()).contains(tag))
                .filter(t -> agentId == null || agentId.isBlank() || agentId.equals(v.agentOf(t.id())))
                .filter(t -> sourceMatches(t, source))
                .filter(t -> titleMatches(t, q))
                .toList();
        int pages = Math.max(1, (live.size() + pageSize - 1) / pageSize);
        int current = Math.min(Math.max(1, page), pages);
        List<TaskDto> items = live.stream().skip((long) (current - 1) * pageSize).limit(pageSize)
                .map(t -> toListDto(t, v)).toList();
        BigDecimal spend = live.stream().map(v::totalSpend).reduce(BigDecimal.ZERO, BigDecimal::add);
        return new TaskPageDto(items, live.size(), current, pageSize, spend);
    }

    private static boolean titleMatches(Task t, String q) {
        if (q == null || q.isBlank()) {
            return true;
        }
        String title = t.title() == null ? "" : t.title().toLowerCase(Locale.ROOT);
        return title.contains(q.strip().toLowerCase(Locale.ROOT));
    }

    /** Narrows to where tasks came from: null/blank = any, "automation" = only that, "!automation" = all but that. */
    private static boolean sourceMatches(Task t, String source) {
        if (source == null || source.isBlank()) {
            return true;
        }
        boolean not = source.startsWith("!");
        return t.source().name().equalsIgnoreCase(not ? source.substring(1) : source) != not;
    }

    /**
     * What the user's tasks can be filtered by, with how many tasks each holds and what they cost. Tasks started by
     * automations are left out: they're listed in their automation's runs, not among the user's work.
     */
    public com.superagent.api.task.TaskFacetsDto facets(String owner) {
        Views v = views();
        List<Task> mine = owned(owner).filter(t -> !v.isChild(t.id()) && sourceMatches(t, NOT_AUTOMATION)).toList();
        Map<String, Facet> tags = new java.util.TreeMap<>();
        Map<String, Facet> agents = new java.util.LinkedHashMap<>();
        Map<String, Facet> sources = new java.util.LinkedHashMap<>();
        for (Task t : mine) {
            BigDecimal spend = v.totalSpend(t);
            v.tags(t.id()).forEach(tag -> tags.computeIfAbsent(tag, k -> new Facet(k, k)).add(spend));
            String agent = v.agentOf(t.id());
            if (agent != null) {
                agents.computeIfAbsent(agent, k -> new Facet(k, v.agentName(k))).add(spend);
            }
            String src = t.source().name().toLowerCase(Locale.ROOT);
            sources.computeIfAbsent(src, k -> new Facet(k, k)).add(spend);
        }
        java.util.function.Function<Map<String, Facet>, List<com.superagent.api.task.TaskFacetsDto.Facet>> out = m ->
                m.values().stream().sorted(Comparator.comparingInt((Facet f) -> -f.count))
                        .map(f -> new com.superagent.api.task.TaskFacetsDto.Facet(f.key, f.label, f.count, f.spend)).toList();
        return new com.superagent.api.task.TaskFacetsDto(out.apply(tags), out.apply(agents), out.apply(sources));
    }

    private static final class Facet {
        final String key;
        final String label;
        int count;
        BigDecimal spend = BigDecimal.ZERO;

        Facet(String key, String label) {
            this.key = key;
            this.label = label;
        }

        Facet add(BigDecimal s) {
            count++;
            spend = spend.add(s);
            return this;
        }
    }

    private static boolean matches(Task t, String status) {
        if (status == null || status.isBlank() || "all".equals(status)) {
            return true;
        }
        if ("active".equals(status)) {
            return t.status() == TaskStatus.PENDING || t.status() == TaskStatus.RUNNING || t.status() == TaskStatus.WAITING;
        }
        return t.status().name().equalsIgnoreCase(status);
    }

    /** The user's overview: counts by state, today's completions (server time zone) and this month's spend. */
    public TaskStatsDto stats(String owner) {
        java.time.ZoneId zone = java.time.ZoneId.systemDefault();
        Instant today = java.time.LocalDate.now(zone).atStartOfDay(zone).toInstant();
        Instant month = java.time.LocalDate.now(zone).withDayOfMonth(1).atStartOfDay(zone).toInstant();
        List<Task> everything = owned(owner).toList();
        Views v = views();
        List<Task> all = everything.stream().filter(t -> !v.isChild(t.id())).toList();
        int active = 0, waiting = 0, doneToday = 0, failed = 0;
        BigDecimal spend = BigDecimal.ZERO;
        for (Task t : everything) { // subtasks cost money too
            if (t.spend() != null && !t.createdAt().isBefore(month)) {
                spend = spend.add(t.spend());
            }
        }
        for (Task t : all) {
            switch (t.status()) {
                case PENDING, RUNNING, WAITING -> active++;
                case NEEDS_CONFIRMATION -> waiting++;
                case DONE -> doneToday += t.finishedAt() != null && !t.finishedAt().isBefore(today) ? 1 : 0;
                case ERROR -> failed++;
                default -> { }
            }
        }
        return new TaskStatsDto(all.size(), active, waiting, doneToday, failed, spend);
    }

    /**
     * Where a task's time went, start to end: waiting before it ran (the scheduler, choosing its model, a free
     * session), each turn broken down, and the gaps between turns, waiting for the user's reply or for a slot again.
     */
    public com.superagent.api.timing.TaskTimingDto timing(String id, String owner) {
        Task task = requireVisible(id, owner);
        List<com.superagent.core.timing.TurnTiming> turns = timings == null ? List.of() : timings.forSessions(List.of(id));
        // Only role and time are needed; a splitting task's summary prompt also needs its text, so only those read
        // the messages and every other task reads the lightweight list.
        com.superagent.plugin.api.SubtaskKind sk = splitter(task);
        List<Instant> summaries;
        List<Instant> replies;
        if (sk != null) {
            List<ChatMessage> asked = runStore.listMessages(id).stream().filter(m -> m.role() == MessageRole.USER)
                    .sorted(java.util.Comparator.comparing(ChatMessage::createdAt)).toList();
            summaries = asked.stream().filter(m -> sk.isSummary(m.content())).map(ChatMessage::createdAt).toList();
            replies = asked.stream().filter(m -> !sk.isSummary(m.content())).map(ChatMessage::createdAt).toList();
        } else {
            summaries = List.of();
            replies = runStore.messageTimes(id).stream().filter(m -> m.role() == MessageRole.USER)
                    .map(com.superagent.core.chat.MessageTime::createdAt).sorted().toList();
        }
        List<com.superagent.api.timing.TaskTimingDto.Segment> out = new ArrayList<>();
        Instant at = task.createdAt();
        for (com.superagent.core.timing.TurnTiming t : turns) {
            if (t.startedAt().isAfter(at)) {
                String kind = out.isEmpty() ? com.superagent.api.timing.TaskTimingDto.WAIT_START
                        : com.superagent.api.timing.TaskTimingDto.WAIT_QUEUE;
                Instant from = at;
                Instant reply = replies.stream().filter(r -> r.isAfter(from) && !r.isAfter(t.startedAt())).findFirst().orElse(null);
                Instant summed = summaries.stream().filter(r -> r.isAfter(from) && !r.isAfter(t.startedAt())).findFirst().orElse(null);
                if (!out.isEmpty() && summed != null) {
                    out.add(com.superagent.api.timing.TaskTimingDto.wait(com.superagent.api.timing.TaskTimingDto.WAIT_SUBTASKS, from, summed));
                    out.add(com.superagent.api.timing.TaskTimingDto.wait(kind, summed, t.startedAt()));
                } else if (!out.isEmpty() && reply != null) {
                    out.add(com.superagent.api.timing.TaskTimingDto.wait(com.superagent.api.timing.TaskTimingDto.WAIT_USER, from, reply));
                    out.add(com.superagent.api.timing.TaskTimingDto.wait(kind, reply, t.startedAt()));
                } else {
                    out.add(com.superagent.api.timing.TaskTimingDto.wait(kind, from, t.startedAt()));
                }
            }
            out.add(com.superagent.api.timing.TaskTimingDto.turn(com.superagent.api.timing.TurnTimingDto.of(t)));
            at = t.finishedAt().isAfter(at) ? t.finishedAt() : at;
        }
        boolean open = task.status() == TaskStatus.PENDING || task.status() == TaskStatus.RUNNING
                || holdsSession(task.status());
        Instant end = open ? Instant.now() : task.finishedAt() != null ? task.finishedAt() : at;
        if (end.isAfter(at)) {
            String kind = task.status() == TaskStatus.NEEDS_CONFIRMATION ? com.superagent.api.timing.TaskTimingDto.WAIT_USER
                    : task.status() == TaskStatus.WAITING ? com.superagent.api.timing.TaskTimingDto.WAIT_SUBTASKS
                    : task.status() == TaskStatus.RUNNING ? com.superagent.api.timing.TaskTimingDto.RUNNING
                    : out.isEmpty() ? com.superagent.api.timing.TaskTimingDto.WAIT_START : com.superagent.api.timing.TaskTimingDto.WAIT_QUEUE;
            if (open || kind.equals(com.superagent.api.timing.TaskTimingDto.WAIT_START)) {
                out.add(com.superagent.api.timing.TaskTimingDto.wait(kind, at, end));
            }
        }
        return new com.superagent.api.timing.TaskTimingDto(task.createdAt(), end, open, out);
    }

    /** What the task remembers: the facts its agent wrote (promoted ones flagged), for anyone who may see the task. */
    public java.util.List<com.superagent.api.task.TaskMemoryDto> memory(String id, String user) {
        Task t = requireVisible(id, user);
        if (memoryFacts == null) {
            return java.util.List.of();
        }
        return memoryFacts.list(com.superagent.core.memory.MemoryScope.TASK, t.id(), false).stream()
                .map(f -> new com.superagent.api.task.TaskMemoryDto(f.id(), f.category(), f.text(), f.sourceRef(),
                        f.pinned(), f.status() != com.superagent.core.memory.MemoryFact.Status.ACTIVE, f.createdAt(),
                        f.updatedAt()))
                .toList();
    }

    /** The task's active facts only, for a read-only report: deleted or non-active facts are left out. */
    public java.util.List<com.superagent.api.task.TaskMemoryDto> activeMemory(String id, String user) {
        Task t = requireVisible(id, user);
        if (memoryFacts == null) {
            return java.util.List.of();
        }
        return memoryFacts.list(com.superagent.core.memory.MemoryScope.TASK, t.id(), true).stream()
                .map(f -> new com.superagent.api.task.TaskMemoryDto(f.id(), f.category(), f.text(), f.sourceRef(),
                        f.pinned(), false, f.createdAt(), f.updatedAt()))
                .toList();
    }

    /** The task's last reply (its conclusion), for anyone who may see the task; null when it has none yet. */
    public String conclusion(String id, String user) {
        requireVisible(id, user);
        return lastAnswer(id);
    }

    public TaskDetailDto detail(String id, String owner) {
        Task task = requireVisible(id, owner);
        List<MessageDto> messages = runStore.listMessages(id).stream().map(m -> toMessageDto(id, m)).toList();
        long total = runStore.countEvents(id);
        List<TaskEventDto> events = runStore.listEventsBefore(id, Long.MAX_VALUE, DETAIL_EVENTS)
                .stream().map(TaskService::toEventDto).toList();
        com.superagent.plugin.api.HarnessState state = harnessState(id).orElse(null);
        return new TaskDetailDto(toDto(task), task.brief(), messages, events, phasesOf(state), harnessDto(state), total);
    }

    /** The newest page of a task's events the detail page loads; earlier ones come on demand. */
    public static final int DETAIL_EVENTS = 200;

    /** The flow's live record for polling: phases and harness view only, no event stream. */
    public com.superagent.api.task.TaskStateDto state(String id, String owner) {
        requireVisible(id, owner);
        com.superagent.plugin.api.HarnessState state = harnessState(id).orElse(null);
        return new com.superagent.api.task.TaskStateDto(phasesOf(state), harnessDto(state),
                state == null ? null : state.reply);
    }

    private static List<TaskPhaseDto> phasesOf(com.superagent.plugin.api.HarnessState state) {
        return state == null ? List.of() : state.steps.stream()
                .map(st -> new TaskPhaseDto(st.key, st.name, st.status.name().toLowerCase(), null, st.note)).toList();
    }

    private com.superagent.api.task.HarnessDto harnessDto(com.superagent.plugin.api.HarnessState state) {
        if (state == null) {
            return null;
        }
        com.superagent.plugin.api.TaskHarness harness = harnesses.get(state.harness);
        return com.superagent.task.harness.HarnessViews.dto(state, harness == null ? null : harness.view(state),
                harness == null || harness.kind().equals(com.superagent.task.harness.general.GeneralHarness.KIND)
                        || harness.kind().equals(com.superagent.task.harness.worktype.WorkTypeHarness.KIND));
    }

    /** A piece of a harness-run task's record fetched on demand (a coding task's diff of one file); empty when none. */
    public String harnessPart(String id, String owner, String name, String arg) {
        requireVisible(id, owner);
        return harnessState(id).map(s -> {
            com.superagent.plugin.api.TaskHarness h = harnesses.get(s.harness);
            if (h == null) {
                return "";
            }
            String part = h.part(h.withParts(s, harnessParts(id)), name, arg);
            return part == null ? "" : part;
        }).orElse("");
    }

    /** Events after a mark (chronological), for incremental polling of a running task. */
    public List<TaskEventDto> eventsFrom(String id, String owner, long afterSeq, int limit) {
        return eventsFrom(id, owner, null, afterSeq, limit);
    }

    /** {@code afterAt} makes the mark robust to platform notes written before they carried a real sequence. */
    public List<TaskEventDto> eventsFrom(String id, String owner, java.time.Instant afterAt, long afterSeq, int limit) {
        requireVisible(id, owner);
        if (afterAt == null && afterSeq <= 0) {
            return runStore.listEventsBefore(id, Long.MAX_VALUE, limit).stream().map(TaskService::toEventDto).toList();
        }
        return runStore.listEventsAfter(id, afterAt, afterSeq, limit).stream().map(TaskService::toEventDto).toList();
    }

    /** The page of events immediately before {@code beforeSeq}: "load earlier" in the run log. */
    public List<TaskEventDto> eventsBefore(String id, String owner, long beforeSeq, int limit) {
        requireVisible(id, owner);
        return runStore.listEventsBefore(id, beforeSeq, limit).stream().map(TaskService::toEventDto).toList();
    }

    /** Lightweight status/progress snapshot for polling, without the event stream. */
    public TaskDto status(String id, String owner) {
        return toDto(requireVisible(id, owner));
    }

    // --- lifecycle ---

    public TaskDto create(CreateTaskRequest request) {
        return create(request, null);
    }

    public TaskDto create(CreateTaskRequest request, String owner) {
        return create(request, owner, null);
    }

    /**
     * {@code owner} is the requesting user (null = the default owner); the files it makes are theirs.
     * {@code agentId} is the agent creating it, whose skills the task then uses (null = all skills).
     */
    public TaskDto create(CreateTaskRequest request, String owner, String agentId) {
        return create(request, owner, agentId, null, null);
    }

    /**
     * As {@link #create(CreateTaskRequest, String, String)}, set off from a chat reply ({@code sessionId}/{@code messageId}),
     * whose conversation then hears how it went. The task runs as that agent (its character and memory), on a model
     * chosen for the job.
     */
    public TaskDto create(CreateTaskRequest request, String owner, String agentId, String sessionId, String messageId) {
        return create(request, owner, agentId, sessionId, messageId, (List<String>) null);
    }

    /**
     * As above, with the links that are its materials ({@code materials}; null = every link in the brief). Each is read
     * first: if any can't be, no task is made ({@link UnreadableMaterialsException} says which and how to fix it), so a
     * task never sets off without what it needs. A subtask ({@link #createSubtask}) skips this: its complex task did it.
     */
    public TaskDto create(CreateTaskRequest request, String owner, String agentId, String sessionId, String messageId,
                          List<String> materials) {
        requireAgentUsable(agentId);
        String who = owner == null || owner.isBlank() ? defaultOwner : owner;
        return create(withMaterials(request, materials, who, agentId, sessionId, messageId), owner, agentId, sessionId,
                messageId, null, null);
    }

    private com.superagent.core.agent.AgentStore agentStore; // null in tests: no suspend checks

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setAgentStore(com.superagent.core.agent.AgentStore agentStore) {
        this.agentStore = agentStore;
    }

    /** A task set off by a suspended agent is refused (an administrator stopped it). */
    private void requireAgentUsable(String agentId) {
        if (agentStore == null || agentId == null || agentId.isBlank()) {
            return;
        }
        agentStore.find(agentId)
                .filter(a -> a.status() == com.superagent.core.agent.AgentStatus.SUSPENDED)
                .ifPresent(a -> {
                    throw new IllegalArgumentException("此 Agent 已被管理员停用，不能新建任务");
                });
    }

    /**
     * A task one agent hands to another of the user's agents from a chat: {@code toAgentId} does it (its character,
     * memory and skills), the result comes back to the chat it was handed off from ({@code sessionId}). Made in a
     * project's lead chat, it belongs to that project and gets its context, though the doer is the member's own agent.
     */
    public TaskDto handOff(CreateTaskRequest request, String owner, String toAgentId, String fromAgentId, String sessionId,
                           String messageId, List<String> materials) {
        requireAgentUsable(toAgentId);
        String who = owner == null || owner.isBlank() ? defaultOwner : owner;
        return create(withMaterials(request, materials, who, toAgentId, sessionId, messageId), owner, toAgentId, sessionId,
                messageId, null, fromAgentId);
    }

    /**
     * Reads a new task's material links. What was read goes into Files and is named in the brief, so the run starts
     * from it instead of fetching again; anything unreadable stops the task from being created.
     */
    private CreateTaskRequest withMaterials(CreateTaskRequest request, List<String> materials, String owner, String agentId,
                                            String sessionId, String messageId) {
        List<String> urls = materials != null
                ? materials.stream().flatMap(m -> LinkUrls.in(m).stream()).distinct().toList()
                : LinkUrls.in(request.brief());
        if (linkReader == null || urls.isEmpty()) {
            return request;
        }
        List<String> checked = urls.subList(0, Math.min(MATERIAL_LINKS, urls.size()));
        String company = TenantContext.require();
        Map<String, java.util.concurrent.Future<LinkContent>> reads = new java.util.LinkedHashMap<>();
        List<LinkContent> read = new ArrayList<>();
        List<UnreadableLinkException> unreadable = new ArrayList<>();
        try (java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            for (String url : checked) {
                reads.put(url, pool.submit(() -> TenantContext.call(company, () -> linkReader.read(url, owner))));
            }
            long deadline = System.nanoTime() + MATERIAL_WAIT.toNanos();
            for (Map.Entry<String, java.util.concurrent.Future<LinkContent>> e : reads.entrySet()) {
                try {
                    read.add(e.getValue().get(Math.max(1, deadline - System.nanoTime()), java.util.concurrent.TimeUnit.NANOSECONDS));
                } catch (java.util.concurrent.ExecutionException ex) {
                    // Anything that stops a material from being read is reported with it, not as a server error.
                    unreadable.add(ex.getCause() instanceof UnreadableLinkException u ? u
                            : new UnreadableLinkException(e.getKey(), "读取出错：" + ex.getCause().getMessage(), "稍后再试"));
                } catch (java.util.concurrent.TimeoutException ex) {
                    e.getValue().cancel(true);
                    unreadable.add(new UnreadableLinkException(e.getKey(), "读取超时", "稍后再试，或把内容导出成文件发过来"));
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("interrupted while reading the task's materials", ex);
                }
            }
        }
        if (!unreadable.isEmpty()) {
            throw new UnreadableMaterialsException(unreadable);
        }
        StringBuilder note = new StringBuilder("\n\n## 已读取的外部资料\n建任务时已经读好下面这些链接");
        note.append(files != null ? "，存进了 Files：用 file_pull 取到工作区再看（或 file_read 直接读），不用再去抓链接。\n" : "。\n");
        for (LinkContent c : read) {
            note.append("- ").append(c.title()).append("（").append(c.url()).append("）");
            if (files != null) {
                com.superagent.core.file.WorkFile f = files.writeText(new FileService.Origin(owner, agentId, null, sessionId,
                        messageId, com.superagent.core.file.WorkFile.ORIGIN_TASK), materialName(c), materialText(c), null);
                note.append(" → 文件 ").append(f.id()).append("（").append(f.name()).append("）");
            }
            note.append(c.complete() ? "" : "，注意只读到了一部分").append('\n');
        }
        if (urls.size() > checked.size()) {
            note.append("链接较多，只预读了前 ").append(checked.size()).append(" 个，其余的用 read_link 读。\n");
        }
        return new CreateTaskRequest(request.title(), (request.brief() == null ? "" : request.brief()) + note, request.source(),
                request.repo(), request.branch(), request.flow(), request.model(), request.agentType(), request.kind(),
                request.tier(), request.continuesFrom(), request.delivery(), request.after(), request.genre(),
                request.requirement(), request.size(), request.requirementScope(), request.runOn());
    }

    private static String materialName(LinkContent c) {
        String title = c.title() == null || c.title().isBlank() ? "资料" : c.title().strip();
        title = title.replaceAll("[\\\\/:*?\"<>|\\s]+", "_");
        return (title.length() > 60 ? title.substring(0, 60) : title) + ".md";
    }

    private static String materialText(LinkContent c) {
        return "# " + c.title() + "\n\n来源：" + c.url() + "\n读取方式：" + (LinkContent.AUTHORIZED.equals(c.via()) ? "用户本人的授权" : "公开内容")
                + "\n读取时间：" + Instant.now() + (c.complete() ? "" : "\n注意：只读到了一部分") + "\n\n---\n\n" + c.text();
    }

    /**
     * A subtask of the complex task {@code parentId}: it runs as the same agent, side by side with its siblings (as
     * many at once as the system settings allow), and its result goes to the complex task, not to a chat or a to-do.
     */
    public TaskDto createSubtask(String parentId, String owner, String title, String brief) {
        Task parent = require(parentId, owner);
        com.superagent.plugin.api.SubtaskKind kind = splitter(parent);
        if (kind == null) {
            throw new IllegalArgumentException("这个任务不能拆子任务");
        }
        if (links == null) {
            throw new IllegalStateException("subtasks need a task link store");
        }
        if (summaryRounds(parent) >= kind.maxRounds()) {
            throw new IllegalArgumentException("已经是最后一轮汇总，不能再派子任务了：请直接写出结论，并写明缺失的部分");
        }
        if (subtaskRoom(parentId) <= 0) {
            throw new IllegalArgumentException("子任务已到上限 " + limits(parent).maxSubtasks() + " 个（为失败的子任务补派的不算在内）："
                    + "请用已有的子任务完成工作");
        }
        String agentId = taskAgents == null ? null : taskAgents.agentOf(parentId).orElse(null);
        boolean parentUserPicked = choices != null && choices.list(parentId).stream()
                .anyMatch(c -> com.superagent.core.task.TaskModelChoice.BY_USER.equals(c.by())
                        && com.superagent.core.task.TaskModelChoice.FOR_TASK.equals(c.purpose()));
        String inheritedModel = parentUserPicked ? parent.model() : null;
        return create(new CreateTaskRequest(title, brief, parent.source().name(), null, null, null, inheritedModel,
                parent.agentType().cliName(), TaskKind.GENERAL.storageName()), owner, agentId, null, null, parentId, null);
    }

    /** How many more subtasks this complex task may hand out: a failed one may be replaced without using up the limit. */
    int subtaskRoom(String parentId) {
        List<Task> kids = children(parentId);
        long failed = kids.stream().filter(k -> k.status() == TaskStatus.ERROR || k.status() == TaskStatus.STOPPED).count();
        int max = tasks.findTask(parentId).map(p -> limits(p).maxSubtasks()).orElse(0);
        return (int) Math.max(0, max + failed - kids.size());
    }

    /** {@code handedFrom}: the agent that handed this task to {@code agentId} (null: it set the task off itself). */
    private TaskDto create(CreateTaskRequest request, String owner, String agentId, String sessionId, String messageId,
                           String parentId, String handedFrom) {
        if (quotas != null) {
            quotas.checkBudget();
        }
        String id = UUID.randomUUID().toString();
        String who = owner == null || owner.isBlank() ? defaultOwner : owner;
        // A new piece of work needs the owner's quota; a complex task's subtasks are part of one already running.
        if (userQuotas != null && parentId == null) {
            userQuotas.checkCanStart(who);
        }
        String continuesFrom = blankToNull(request.continuesFrom());
        if (continuesFrom != null) {
            Task before = requireCollaborator(continuesFrom, who);
            if (agentId == null && taskAgents != null) {
                agentId = taskAgents.agentOf(before.id()).orElse(null); // the same agent carries on its own work
            }
        }
        AgentType agentType = AgentType.fromString(request.agentType());
        String model = blankToNull(request.model());
        // A stand-in until just before it runs: then its model is chosen for the job (TaskModelSelector).
        if (!runners.containsKey(agentType)) {
            // Fail at creation rather than letting the task start and error with "no runner".
            throw new IllegalArgumentException("Agent " + agentType.cliName() + " can't run tasks here yet; available: "
                    + runners.keySet().stream().map(AgentType::cliName).sorted().toList());
        }
        TaskSource source = parseSource(request.source());
        // one level: a subtask doesn't split
        java.util.List<com.superagent.plugin.api.TaskKindPlugin> kinds = new ArrayList<>(harnesses.values());
        kinds.addAll(splitters.values());
        String requestedKind = request.kind() == null ? "" : request.kind().strip().toLowerCase(java.util.Locale.ROOT);
        if (pluginAvailability != null && !requestedKind.isEmpty() && !requestedKind.equals("auto")
                && !pluginAvailability.enabled(requestedKind)
                && (harnesses.containsKey(requestedKind) || splitters.containsKey(requestedKind))) {
            throw new IllegalArgumentException("这个任务类型已被管理员停用：" + requestedKind);
        }
        if (parentId == null && pluginAvailability != null) {
            kinds.removeIf(h -> !pluginAvailability.enabled(h.kind()));
        }
        String kind = parentId != null ? TaskKind.GENERAL.storageName() : resolveKind(request, kinds);
        com.superagent.plugin.api.TaskHarness harness = harnesses.get(kind);
        if (harness != null && harness.codes() && blankToNull(request.brief()) == null
                && (parentId != null || requirements(request.requirement()).isEmpty())) {
            throw new IllegalArgumentException("编码任务需要说明要做什么、怎样算完成，或者关联一条需求");
        }
        // A task belongs to the project of the agent that set it off; a subtask or follow-on, to its origin's.
        String from = parentId != null ? parentId : continuesFrom;
        String repo = blankToNull(request.repo());
        String runOn = blankToNull(request.runOn());
        if (runLocations != null && repo != null) {
            if (onSomeonesComputer(repo)) {
                runOn = com.superagent.worker.hub.RunLocations.MY_COMPUTER; // a repository on a computer is only reached there
            } else if (com.superagent.worker.hub.RunLocations.MY_COMPUTER.equals(runLocations.where(runOn, who, agentId, from))
                    && projects != null && !"pr".equalsIgnoreCase(request.delivery())) {
                // On their own computer, a project's repository is their own checkout of it, where they said it is; a
                // pull request is opened from a clone of the project's address instead.
                String via = handedFrom != null && projects.projectOfAgent(handedFrom).isPresent() ? handedFrom : agentId;
                String given = repo;
                java.util.Optional<String> own = via == null ? java.util.Optional.empty()
                        : projects.projectOfAgent(via).flatMap(project -> projects.localRepoPath(project, given, who));
                if (own.isPresent()) {
                    repo = own.get();
                    runOn = com.superagent.worker.hub.RunLocations.MY_COMPUTER;
                }
            }
        }
        if (harness != null) {
            harness.precheck(params(request, repo), who, harnessHost);
        }
        Instant now = Instant.now();
        String via = projects == null ? null : handedFrom != null && projects.projectOfAgent(handedFrom).isPresent() ? handedFrom
                : agentId != null ? agentId
                : from == null || taskAgents == null ? null : taskAgents.agentOf(from).orElse(null);
        if (parentId == null && projects != null && via != null) {
            String projectId = projects.projectOfAgent(via).orElse(null);
            String refusal = projectId == null ? null : projects.budgetRefusal(projectId);
            if (refusal != null) {
                throw new IllegalArgumentException(refusal);
            }
        }
        List<String> requirements = parentId != null ? List.of() : requirements(request.requirement());
        String requirementProject = requirements.isEmpty() || projects == null || via == null ? null
                : projects.projectOfAgent(via).orElse(null);
        String requestedScope = request.requirementScope();
        String requirementScope = requestedScope == null ? RequirementSource.scopeOf(requirementProject)
                : requestedScope.strip();
        if ("pool".equals(requirementScope)) {
            requirementScope = RequirementSource.POOL_SCOPE;
        }
        if (!requirements.isEmpty()) {
            if (requirementLinks == null) {
                throw new IllegalArgumentException("需求关联不可用");
            }
            if (!requirementScope.isEmpty() && (!requirementScope.equals(requirementProject)
                    || !projects.member(requirementProject, who))) {
                throw new IllegalArgumentException("任务只能关联同一项目的需求，或公司需求池的需求");
            }
            // Validate every one first: an invalid key fails the whole task, with nothing linked.
            for (String requirement : requirements) {
                requirementLinks.check(requirementScope, requirement);
            }
        }
        List<String> after = parentId != null ? List.of() : TaskDependencies.named(request.after(), continuesFrom);
        if (dependencies != null) {
            after.forEach(d -> requireVisible(d, who)); // only tasks its creator can see; a missing one is "not found"
            dependencies.record(id, after, now); // before the task row: the scheduler must never see it without them
        } else if (request.after() != null && !request.after().isEmpty()) {
            throw new IllegalStateException("waiting for other tasks needs a task dependency store");
        }
        // No workspace yet: it comes from the session this task is scheduled onto.
        // The kind is stored in the (otherwise unused) flow column — zero migration.
        Task task = new Task(id, cleanTitle(request.title()), blankToNull(request.brief()),
                source,
                repo, blankToNull(request.branch()), kind,
                TaskStatus.PENDING, 0, BigDecimal.ZERO, model, agentType,
                null, who, null, now, null, null, now, null);
        if (harness != null) {
            // Before the task row: the scheduler may pick it up at once, and then must find it a harness task.
            saveHarness(id, harness.start(task, params(request, repo, humanMergeRepo(repo, via, who))));
        } else if (splitters.containsKey(kind) && splitters.get(kind).checksConclusion() && general() != null) {
            // Its conclusion is checked: only a complex task created with this record is (not one from before).
            saveHarness(id, general().startSummary(kind));
        }
        String placed = null;
        if (runLocations != null) {
            // Before the task row: the scheduler may place it at once. A subtask runs where its parent does, a
            // follow-on where the task it carries on did.
            placed = runLocations.decideForTask(id, runOn, who, agentId, from);
        }
        boolean ownComputer = com.superagent.worker.hub.RunLocations.MY_COMPUTER.equals(placed);
        if (ownComputer && blankToNull(request.agentType()) == null) {
            // No CLI asked for: one that is on their computer and runs on its own sign-in, not a default it may lack.
            AgentType there = cliOnTheirComputer(who, task.agentType());
            if (there != task.agentType()) {
                task = task.withModel(task.model(), there, null);
            }
        }
        if (selector != null && selector.taskModels() != null) {
            var offered = selector.taskModels();
            String cli = task.agentType().cliName();
            String requestedModel = task.model();
            if (requestedModel != null) {
                if (!requestedModel.matches("[a-z0-9][a-z0-9._-]*")) {
                    throw new IllegalArgumentException("模型名格式不合法：只允许小写字母、数字和 . _ - 字符，且不能以 . _ - 开头。");
                }
                if (offered.stream().noneMatch(m -> taskModelMatches(m, requestedModel, cli))) {
                    throw new IllegalArgumentException("模型 " + requestedModel + " 未启用、不可用或未允许用于任务，请在 Supported models 中检查配置。");
                }
            }
            if (ownComputer && task.model() == null) {
                // A model the company allows for tasks on this CLI, else (none set for it) the CLI's own default there:
                // on the employee's own sign-in no company Key is used.
                String chosen = offered.stream().filter(m -> cli.equalsIgnoreCase(m.cli()))
                        .map(com.superagent.core.task.TaskModelSelector.ModelOption::model).findFirst().orElse(null);
                if (chosen != null) {
                    task = task.withModel(chosen, task.agentType(), null);
                }
            }
        } else if (ownComputer && task.model() != null) {
            // Legacy selectors do not expose a task-model allowlist.
            task = task.withModel(null, task.agentType(), null);
        }
        try {
            tasks.save(task);
        } catch (RuntimeException e) {
            if (dependencies != null && !after.isEmpty()) {
                dependencies.clear(id); // no task, nothing to wait
            }
            throw e;
        }
        tasks.assignNumber(id);
        if (links != null && (parentId != null || continuesFrom != null)) {
            // Before the scheduler can see it: admission holds subtasks back to the parallel limit.
            links.save(new com.superagent.core.task.TaskLink(id, parentId, continuesFrom, now));
        }
        if (agentId != null && skills != null) {
            skills.bindTaskToAgent(id, agentId); // before scheduling, so the first turn already has them
        }
        if (agentId != null && taskAgents != null) {
            taskAgents.link(id, agentId, sessionId, messageId); // so the agent's panel and chat can show the work it set off
        }
        if (projects != null) {
            projects.recordTask(id, via);
        }
        if (!requirements.isEmpty()) {
            // Each requirement's tags go on the task too, so the task list can be filtered by them.
            List<String> tags = new ArrayList<>();
            for (String requirement : requirements) {
                List<String> mine = requirementLinks.link(id, requirementScope, requirement,
                        agentId != null ? "agent:" + agentId : who);
                if (mine != null) {
                    for (String tag : mine) {
                        if (!tags.contains(tag)) {
                            tags.add(tag);
                        }
                    }
                }
            }
            if (tagStore != null && !tags.isEmpty()) {
                tagStore.set(id, cleanTags(tags));
            }
        }
        if (choices != null && ownComputer) {
            // On their own computer, on their own sign-in: the CLI it was set to, not one the company's tiers pick
            // (admit sees the task decided and doesn't judge; it never moves to a dearer company model either).
            recordChoice(ownComputerChoice(task, blankToNull(request.agentType()) != null, now));
        } else if (selector != null && selector.enabled() && choices != null && model != null) {
            // User explicitly named a model: admit sees this choice and skips difficulty judging.
            recordChoice(new com.superagent.core.task.TaskModelChoice(task.id(), 0,
                    com.superagent.core.task.TaskModelChoice.BY_USER, null, null,
                    model, task.agentType().cliName(), null, null,
                    "创建任务时指定了 " + model + "，就用它。", now));
        } else if ((selector == null || !selector.enabled()) && choices != null) {
            // Nothing will judge this task (admit skips choosing): say now why it runs on what it runs on.
            choices.save(defaultChoice(task, request, agentId, now));
        }
        log.info("created task {} ({}), kind={}{}", id, task.title(), kind,
                parentId != null ? ", subtask of " + parentId : continuesFrom != null ? ", carrying on " + continuesFrom : "");
        publish(task, agentId);
        Runnable wake = wakeScheduler;
        if (wake != null) {
            wake.run(); // recorded now, run by the scheduler
        } else if (after.isEmpty() || dependencies == null) {
            admit(task);
        }
        return toDto(task);
    }

    /**
     * "Don't wait, run it": a task stuck because one it waits for failed or was stopped drops what it waits for, so
     * the scheduler starts it on its next pass. One that is only waiting starts by itself and is refused.
     */
    public TaskDto runNow(String id, String owner) {
        Task task = requireCollaborator(id, owner);
        if (dependencies == null || task.status() != TaskStatus.PENDING || task.workspaceDir() != null
                || TaskDependencies.wait(dependencies.of(id), d -> tasks.findTask(d).orElse(null), this::finished).blocker() == null) {
            throw new TaskNotBlockedException(id);
        }
        dependencies.clear(id);
        log.info("task {}: no longer waits for other tasks (run now)", id);
        Runnable wake = wakeScheduler;
        if (wake != null) {
            wake.run();
        } else {
            admit(task);
        }
        return toDto(task);
    }

    /**
     * Makes a task that has not started yet wait for another one (the project SuperAgent ordering parallel tasks on
     * one repository). Already waiting for it is fine; a task already started, or a wait that would make the two
     * wait for each other, is refused.
     */
    public TaskDto waitFor(String id, String dependsOnId, String owner) {
        Task task = requireCollaborator(id, owner);
        Task dependsOn = requireVisible(dependsOnId, owner);
        if (task.id().equals(dependsOn.id())) {
            throw new IllegalArgumentException("任务不能等它自己");
        }
        if (dependencies == null) {
            throw new IllegalStateException("waiting for other tasks needs a task dependency store");
        }
        if (task.status() != TaskStatus.PENDING || task.workspaceDir() != null
                || admitted.containsKey(task.id()) || admitted.containsKey(dependsOn.id())) {
            throw new IllegalArgumentException("任务已经开始，不能再改它等谁");
        }
        if (dependencies.of(task.id()).stream().anyMatch(d -> d.dependsOn().equals(dependsOn.id()))) {
            return toDto(task);
        }
        if (waitsFor(dependsOn.id(), task.id(), dependencies.byTask(), new java.util.HashSet<>())) {
            throw new IllegalArgumentException("会让两个任务互相等待");
        }
        dependencies.record(task.id(), List.of(dependsOn.id()), Instant.now());
        log.info("task {} now waits for {}", task.id(), dependsOn.id());
        Runnable wake = wakeScheduler;
        if (wake != null) {
            wake.run();
        }
        return toDto(task);
    }

    private static boolean waitsFor(String from, String target,
                                    Map<String, List<com.superagent.core.task.TaskDependency>> waits,
                                    java.util.Set<String> seen) {
        if (from == null || !seen.add(from)) {
            return false;
        }
        for (com.superagent.core.task.TaskDependency d : waits.getOrDefault(from, List.of())) {
            if (target.equals(d.dependsOn()) || waitsFor(d.dependsOn(), target, waits, seen)) {
                return true;
            }
        }
        return false;
    }

    /**
     * The kind the creator named; else the plugin that claims what it was given (coding: a repository), else general.
     * Never guessed from the wording: "实现", "接口" or "测试" turn up in all sorts of work.
     */
    static String resolveKind(CreateTaskRequest request, java.util.Collection<? extends com.superagent.plugin.api.TaskKindPlugin> plugins) {
        String k = request.kind();
        if (k != null && !k.isBlank() && !k.equalsIgnoreCase("auto")) {
            String named = k.strip().toLowerCase(java.util.Locale.ROOT);
            boolean known = plugins.stream().anyMatch(h -> h.kind().equals(named))
                    || java.util.Arrays.stream(TaskKind.values()).anyMatch(t -> t.storageName().equals(named));
            return known ? named : TaskKind.GENERAL.storageName(); // a kind since retired (writing, research) is general
        }
        com.superagent.plugin.api.TaskParams p = params(request, blankToNull(request.repo()));
        return plugins.stream().filter(h -> h.claims(p)).map(com.superagent.plugin.api.TaskKindPlugin::kind).findFirst()
                .orElse(TaskKind.GENERAL.storageName());
    }

    private static com.superagent.plugin.api.TaskParams params(CreateTaskRequest r, String repo) {
        return params(r, repo, false);
    }

    private static com.superagent.plugin.api.TaskParams params(CreateTaskRequest r, String repo, boolean humanMerge) {
        return new com.superagent.plugin.api.TaskParams(repo, blankToNull(r.branch()), blankToNull(r.delivery()),
                blankToNull(r.genre()), blankToNull(r.size()), humanMerge);
    }

    // --- admission (driven by TaskScheduler) ---

    /** The scheduler takes over admitting new tasks; {@code wake} prompts it to look now. */
    void useScheduler(Runnable wake) {
        this.wakeScheduler = wake;
    }

    /** A dependency row this old whose task never got saved is left over from a creation that failed. */
    private static final java.time.Duration ORPHAN_DEPENDENCY_AGE = java.time.Duration.ofMinutes(10);

    /** New tasks waiting to start, oldest first, that nothing has taken up yet. */
    List<Task> awaitingAdmission() {
        List<Task> all = tasks.listTasks();
        List<Task> waiting = all.stream()
                .filter(t -> t.status() == TaskStatus.PENDING && t.workspaceDir() == null
                        && t.assigneeType() == AssigneeType.AGENT)
                .sorted(Comparator.comparing(Task::createdAt)).toList();
        Set<String> ids = new java.util.HashSet<>();
        waiting.forEach(t -> ids.add(t.id()));
        String company = TenantContext.require();
        admitted.entrySet().removeIf(e -> company.equals(e.getValue()) && !ids.contains(e.getKey())); // started, stopped or deleted since
        if (dependencies != null) {
            // Only tasks whose dependencies are all done; the limits below apply to those as before.
            Map<String, Task> byId = new HashMap<>();
            all.forEach(t -> byId.put(t.id(), t));
            waiting = dependencies.ready(waiting, byId, this::finished, now -> now.minus(ORPHAN_DEPENDENCY_AGE));
        }
        Map<String, String> parents = parentsOf();
        Map<String, Integer> room = new HashMap<>();
        List<Task> out = new ArrayList<>();
        for (Task t : waiting) {
            if (admitted.containsKey(t.id())) {
                continue;
            }
            String parent = parents.get(t.id());
            if (parent == null) {
                out.add(t);
                continue;
            }
            // A complex task's subtasks: no more running at once than the system settings allow.
            int free = room.computeIfAbsent(parent, p -> tasks.findTask(p).map(pt -> limits(pt).maxParallel()).orElse(0) - (int) all.stream()
                    .filter(k -> p.equals(parents.get(k.id())))
                    .filter(k -> k.status() == TaskStatus.RUNNING || admitted.containsKey(k.id())
                            || (k.status() == TaskStatus.PENDING && k.workspaceDir() != null))
                    .count());
            if (free > 0) {
                out.add(t);
                room.put(parent, free - 1);
            }
        }
        if (quotas != null) {
            // The company's limit on tasks running at once: the rest wait for the next sweep.
            int running = (int) all.stream().filter(k -> k.status() == TaskStatus.RUNNING || admitted.containsKey(k.id())
                    || (k.status() == TaskStatus.PENDING && k.workspaceDir() != null)).count();
            List<Task> admit = new ArrayList<>();
            for (Task t : out) {
                if (!quotas.canStartTask(running + admit.size())) {
                    break;
                }
                admit.add(t);
            }
            return admit;
        }
        return out;
    }

    /**
     * Complex tasks whose subtasks have all finished carry on: they sum up. Run by the scheduler on every pass, so it
     * happens after a restart too.
     */
    void sumUpFinished() {
        if (links == null) {
            return;
        }
        for (Task t : tasks.listTasks()) {
            if (t.status() != TaskStatus.WAITING) {
                continue;
            }
            List<Task> kids = children(t.id());
            if (kids.stream().allMatch(this::finished)) {
                sumUp(t, kids);
            }
        }
    }

    private void sumUp(Task parent, List<Task> kids) {
        com.superagent.plugin.api.SubtaskKind kind = splitter(parent);
        if (kind == null) {
            return; // its plugin is gone: it stays waiting rather than being told what a kind no longer here would say
        }
        List<com.superagent.plugin.api.SubtaskKind.ChildResult> results = kids.stream()
                .map(k -> new com.superagent.plugin.api.SubtaskKind.ChildResult(k, lastAnswer(k.id()), k.error())).toList();
        int round = summaryRounds(parent) + 1;
        String prompt = kind.summary(results, round, round < kind.maxRounds() ? subtaskRoom(parent.id()) : 0);
        log.info("task {}: its {} subtasks have finished, summing up (round {})", parent.id(), kids.size(), round);
        summedSubtasks.put(parent.id(), kids.size());
        long done = kids.stream().filter(k -> k.status() == TaskStatus.DONE).count();
        // Said in its run before the summary starts: the summary can take minutes with nothing else to show.
        runStore.appendEvent(AgentEvent.of(parent.id(), Long.MAX_VALUE, AgentEventType.SYSTEM,
                "子任务都结束了（" + kids.size() + " 个，" + done + " 个完成" + (done < kids.size() ? "，" + (kids.size() - done) + " 个未完成" : "")
                        + "），开始" + (round > 1 ? "第 " + round + " 轮" : "") + "汇总。"));
        carryOn(parent.id(), prompt);
    }

    /**
     * Continues a waiting complex task in its own session with {@code prompt}, kept as its next message (so a restart
     * that drops the queue resumes from it). Does nothing once the task has moved on.
     */
    private void carryOn(String taskId, String prompt) {
        synchronized (schedulerLock) {
            Task task = tasks.findTask(taskId).filter(t -> t.status() == TaskStatus.WAITING).orElse(null);
            if (task == null) {
                return;
            }
            String sessionId = boundSessionId(task);
            runStore.appendMessage(new ChatMessage(UUID.randomUUID().toString(), taskId, MessageRole.USER, prompt, Instant.now()));
            TaskSessionPool.Lease lease = pool.acquireSession(task.createdBy(), task.agentType(), taskId, sessionId, task.workspaceDir());
            if (lease != null) {
                resumeRun(task, lease, prompt);
            } else {
                tasks.save(task.withStatus(TaskStatus.PENDING));
                queues.computeIfAbsent(task.createdBy(), k -> new ArrayDeque<>())
                        .addLast(new QueuedRun(taskId, prompt, false, sessionId));
            }
        }
    }

    private com.superagent.worker.hub.WorkspacePlacement placement;

    /** Where new task workspaces go: on a Worker (absent, in tests: this server). */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setPlacement(com.superagent.worker.hub.WorkspacePlacement placement) {
        this.placement = placement;
        pool.placeWith(new TaskSessionPool.Placer() {
            @Override
            public String place(String sessionId, AgentType cli, String owner, String runOn) {
                return placement.place("tasks", sessionId, cli == null ? null : cli.cliName(), owner, runOn);
            }

            @Override
            public String place(String sessionId, AgentType cli, String owner, String runOn, String projectId) {
                return projectId == null ? place(sessionId, cli, owner, runOn)
                        : placement.placeInProject(projectId, "tasks", sessionId,
                                cli == null ? null : cli.cliName(), owner, runOn);
            }

            @Override
            public String projectOf(String taskId) {
                return projects == null ? null : projects.projectOfTask(taskId).orElse(null);
            }

            @Override
            public boolean usable(String workspace) {
                return placement.usable(workspace);
            }

            @Override
            public String runOn(String taskId) {
                return runLocations == null ? com.superagent.worker.hub.RunLocations.CLOUD : runLocations.forTask(taskId);
            }

            @Override
            public boolean fits(String workspace, String runOn, String owner) {
                // An idle session on a computer its owner is using now takes nothing new (a new one then waits).
                return placement.fits(workspace, runOn, owner) && !placement.heldByItsOwner(workspace);
            }
        });
    }

    private com.superagent.worker.hub.RunLocations runLocations;
    private com.superagent.worker.hub.PersonalRuns personalRuns;

    /** Runs on employees' own computers: their own sign-in (absent, in tests: none). */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setPersonalRuns(com.superagent.worker.hub.PersonalRuns personalRuns) {
        this.personalRuns = personalRuns;
    }

    /** None of the company's Keys or model choices go to an employee's computer (v0.4 §7). */
    private AgentRunRequest onTheirAccount(AgentRunRequest request) {
        return personalRuns == null ? request : request.model() == null
                ? personalRuns.onTheirAccount(request) : personalRuns.onTheirAccountForTask(request);
    }

    /** Where tasks run: the cloud, or their owner's computer (absent, in tests: the cloud). */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setRunLocations(com.superagent.worker.hub.RunLocations runLocations) {
        this.runLocations = runLocations;
    }

    /** Done with, as far as its complex task is concerned: finished, stopped, or failed with no retries left. */
    boolean finished(Task t) {
        return switch (t.status()) {
            case DONE, STOPPED, DELETED -> true;
            case ERROR -> runStates.find(t.id()).map(r -> r.attemptCount() >= MAX_ATTEMPTS).orElse(false);
            default -> false;
        };
    }

    /** Whether the complex task handed out subtasks since it last summed up (so this turn was a plan, not a conclusion). */
    private boolean handedOutWork(Task task) {
        Integer summed = summedSubtasks.get(task.id());
        if (summed != null) {
            return children(task.id()).size() > summed;
        }
        // Nothing summed in this process (its first split, or after a restart): by time, as only the clock is left.
        com.superagent.plugin.api.SubtaskKind kind = splitter(task);
        Instant lastSummary = runStore.listMessages(task.id()).stream()
                .filter(m -> m.role() == MessageRole.USER && kind != null && kind.isSummary(m.content()))
                .map(ChatMessage::createdAt).max(Comparator.naturalOrder()).orElse(Instant.MIN);
        return children(task.id()).stream().anyMatch(k -> k.createdAt().isAfter(lastSummary));
    }

    /**
     * How many subtasks a complex task had when its latest summary started: more after the summary turn means it
     * handed out more work. Counted, not compared by time: a clock set back (NTP, a VM resuming) made subtasks look
     * newer than the summary after them, and the task summed up again and again, a paid turn each time.
     */
    private final Map<String, Integer> summedSubtasks = new java.util.concurrent.ConcurrentHashMap<>();

    /** The subtasks' results as the complex task's messages count them: one summing-up round per mark. */
    private int summaryRounds(Task task) {
        com.superagent.plugin.api.SubtaskKind kind = splitter(task);
        return kind == null ? 0 : (int) runStore.listMessages(task.id()).stream()
                .filter(m -> m.role() == MessageRole.USER && kind.isSummary(m.content())).count();
    }

    /** The task's last reply: what it came up with. */
    String lastAnswer(String taskId) {
        List<ChatMessage> messages = runStore.listMessages(taskId);
        for (int i = messages.size() - 1; i >= 0; i--) {
            ChatMessage m = messages.get(i);
            if (m.role() == MessageRole.ASSISTANT && m.content() != null && !m.content().isBlank()) {
                return m.content();
            }
        }
        return null;
    }

    /** A complex task's subtasks, oldest first, deleted ones left out. */
    List<Task> children(String parentId) {
        if (links == null) {
            return List.of();
        }
        return links.children(parentId).stream().map(tasks::findTask).flatMap(java.util.Optional::stream)
                .filter(t -> t.status() != TaskStatus.DELETED).toList();
    }

    /** Subtask id → its complex task. */
    private Map<String, String> parentsOf() {
        Map<String, String> out = new HashMap<>();
        if (links != null) {
            links.all().stream().filter(l -> l.parentId() != null).forEach(l -> out.put(l.taskId(), l.parentId()));
        }
        return out;
    }

    private boolean isSubtask(String taskId) {
        return links != null && links.find(taskId).map(l -> l.parentId() != null).orElse(false);
    }

    /** A task that keeps its session between turns: paused on a question, or a complex task waiting on its subtasks. */
    private static boolean holdsSession(TaskStatus s) {
        return s == TaskStatus.NEEDS_CONFIRMATION || s == TaskStatus.WAITING;
    }

    /**
     * Takes a new task up: first its model, when none was decided yet (a model is asked, so on a
     * worker thread), then a session. Where task dependencies will be checked, when there are some.
     */
    void admit(Task task) {
        if (admitted.putIfAbsent(task.id(), TenantContext.require()) != null) {
            return;
        }
        boolean decided = choices == null || !choices.list(task.id()).isEmpty();
        if (selector == null || !selector.enabled() || decided) {
            schedule(task);
            return;
        }
        executor.execute(TenantContext.wrap(() -> {
            try {
                chooseModel(task);
            } catch (RuntimeException e) {
                log.warn("choosing a model for task {} failed; it runs on {}", task.id(), task.model(), e);
            }
            tasks.findTask(task.id()).filter(t -> t.status() == TaskStatus.PENDING && t.workspaceDir() == null)
                    .ifPresentOrElse(this::schedule, () -> admitted.remove(task.id()));
        }));
    }

    private void chooseModel(Task task) {
        // A complex task's plan and conclusion decide everything; its subtasks are each matched to a cheap model.
        var choice = (splits(task) ? selector.strongest(task).or(() -> selector.choose(task)) : selector.choose(task)).orElse(null);
        if (choice == null) {
            return; // nothing can run: the stand-in stays, and fails at the runner with a clear error
        }
        if (!choice.refused() && com.superagent.core.task.TaskModelChoice.BY_FIXED.equals(choice.by())
                && !runners.containsKey(AgentType.fromString(choice.cli()))) {
            choice = new com.superagent.core.task.TaskModelChoice(task.id(), 0, choice.by(), null, null, null, null, null,
                    choice.candidates(), choice.reasoning() + "（但 " + choice.model() + " 要用 " + choice.cli()
                    + "，这里还不能用它执行任务；开启了固定模型，不改用其他模型。）", choice.createdAt());
        }
        if (choice.refused()) {
            recordChoice(choice);
            runStore.appendEvent(AgentEvent.of(task.id(), Long.MAX_VALUE, AgentEventType.ERROR, choice.reasoning()));
            settle(task, TaskStatus.ERROR, 0, choice.reasoning(), BigDecimal.ZERO);
            return;
        }
        AgentType type = AgentType.fromString(choice.cli());
        if (!runners.containsKey(type)) {
            choice = new com.superagent.core.task.TaskModelChoice(task.id(), 0, com.superagent.core.task.TaskModelChoice.BY_FALLBACK,
                    choice.difficulty(), task.tier(), task.model(), task.agentType().cliName(), choice.judge(), choice.candidates(),
                    choice.reasoning() + "（选中的 " + choice.model() + " 要用 " + choice.cli() + "，这里还不能用它执行任务，改用默认的 "
                            + task.model() + "。）", choice.createdAt());
            type = task.agentType();
        }
        recordChoice(choice);
        AgentType runOn = type;
        String model = choice.model();
        String tier = choice.tier();
        tasks.findTask(task.id()).filter(t -> t.status() == TaskStatus.PENDING)
                .ifPresent(t -> tasks.save(t.withModel(model, runOn, tier)));
        log.info("task {} will run on {} ({}), decided by {}", task.id(), model, tier, choice.by());
    }

    /**
     * Why a task runs on what it runs on when tiers are off: nothing is judged, so the reason is where the model came
     * from (the creator, or the configured defaults) and what else could have run it.
     */
    private com.superagent.core.task.TaskModelChoice defaultChoice(Task task, CreateTaskRequest request, String agentId,
                                                                  Instant at) {
        String runs = effectiveModel(task);
        String shown = runs != null ? runs : task.agentType().cliName() + " 自己的默认模型";
        StringBuilder why = new StringBuilder("没有开启模型分档，所以不按任务难度选模型，按默认规则：");
        if (task.model() != null) {
            String who = "automation".equals(request.source()) ? "这个定时任务" : agentId != null ? "发起它的 Agent" : "创建任务时";
            why.append(who).append("指定了 ").append(task.model()).append("，就用它。");
        } else if (runs != null && task.agentType() == AgentType.CLAUDE) {
            why.append("创建时没有指定模型，用部署配置的默认模型 ").append(runs).append("（superagent.agent.default-model）。");
        } else if (runs != null) {
            why.append("创建时没有指定模型，用 ").append(task.agentType().cliName())
                    .append(" 下第一个通过可用性检查的模型 ").append(runs).append("。");
        } else {
            why.append("创建时没有指定模型，系统也没有配置默认模型，由 ").append(task.agentType().cliName())
                    .append(" 用它自己的默认模型。");
        }
        why.append("想让系统按任务难度自动挑模型，可以在系统设置里开启「按档位选择模型」。");
        return new com.superagent.core.task.TaskModelChoice(task.id(), 1, com.superagent.core.task.TaskModelChoice.BY_DEFAULT,
                null, null, shown, task.agentType().cliName(), null, runnableModels(), why.toString(), at);
    }

    /** A choice as it runs on an employee's own computer: its CLI, on that CLI's own default model. */
    /**
     * A review on the employee's own computer, on {@code c}'s CLI and their own sign-in. On the same CLI as the work, it
     * switches to another model their account there lists (the one they set for reviews, else the first that isn't
     * the default), so the work isn't judged by the model that did it; none listed: the CLI's default.
     */
    private com.superagent.core.task.TaskModelChoice ownReview(Task task, com.superagent.core.task.TaskModelChoice c) {
        if (c.cli() == null || placement == null || !c.cli().equals(task.agentType().cliName())) {
            return onOwnSignIn(c);
        }
        List<String> listed = placement.modelsOnTheirComputer(task.createdBy(), c.cli());
        java.util.Optional<String> chosen = placement.reviewModelOnTheirComputer(task.createdBy()).filter(listed::contains);
        boolean set = chosen.isPresent();
        if (chosen.isEmpty()) {
            chosen = listed.stream().filter(m -> !DEFAULT_MODELS.contains(m.toLowerCase(java.util.Locale.ROOT))).findFirst();
        }
        if (chosen.isEmpty()) {
            return onOwnSignIn(c);
        }
        return new com.superagent.core.task.TaskModelChoice(c.taskId(), c.seq(), c.by(), c.difficulty(), c.tier(),
                chosen.get(), c.cli(), c.judge(), c.candidates(),
                "评审在员工自己的电脑上跑，用 " + c.cli() + " 本机登录的账号；" + (set ? "用你在「我的电脑」里设的评审模型 "
                        : "换成账号里另一个模型 ") + chosen.get() + "，不让做事的默认模型自己评自己。",
                c.createdAt());
    }

    /**
     * A review on the employee's own computer, where every CLI runs on its own sign-in and default model: so a different
     * CLI than the one that did the work is what makes it another model. The picked one when it is different, else the
     * first other CLI there ({@code able}, in the catalog's order); only the work's own CLI there: another model its
     * account lists (see {@link #ownReview}), and when there is none, said plainly that the model reviews its own work.
     */
    private java.util.Optional<com.superagent.core.task.TaskModelChoice> ownReviewer(
            Task task, java.util.Optional<com.superagent.core.task.TaskModelChoice> picked, List<String> able) {
        String dev = task.agentType().cliName();
        var taskModels = selector == null ? null : selector.taskModels();
        if (taskModels != null) {
            var usable = taskModels.stream().filter(m -> able.contains(m.cli()))
                    .filter(m -> placement != null && placement.modelsOnTheirComputer(task.createdBy(), m.cli()).contains(m.model()))
                    .toList();
            var other = usable.stream().filter(m -> !m.model().equals(task.model()) || !m.cli().equals(dev)).findFirst();
            var selected = other.or(() -> usable.stream().findFirst());
            return selected.map(m -> new com.superagent.core.task.TaskModelChoice(task.id(), 0,
                    com.superagent.core.task.TaskModelChoice.BY_REVIEWER, null, null, m.model(), m.cli(), null,
                    null, "评审使用这台电脑可运行且允许用于任务的模型 " + m.model() + "。", Instant.now()));
        }
        if (picked.filter(c -> c.cli() != null && !c.cli().equals(dev)).isPresent()) {
            return picked.map(c -> ownReview(task, c));
        }
        java.util.Optional<String> other = able.stream().filter(cli -> !cli.equals(dev)).findFirst();
        if (other.isPresent()) {
            return java.util.Optional.of(new com.superagent.core.task.TaskModelChoice(task.id(), 0,
                    com.superagent.core.task.TaskModelChoice.BY_REVIEWER, null, null, other.get() + " 自己的默认模型",
                    other.get(), null, String.join("、", able),
                    "评审在员工自己的电脑上跑，每个 CLI 都用本机登录的账号和它自己的默认模型：开发用的是 " + dev
                            + "，评审换成这台电脑上的 " + other.get() + "，不让做事的模型自己评自己。",
                    Instant.now()));
        }
        com.superagent.core.task.TaskModelChoice same = ownReview(task, picked.orElseGet(() ->
                new com.superagent.core.task.TaskModelChoice(task.id(), 0, com.superagent.core.task.TaskModelChoice.BY_REVIEWER,
                        null, null, dev + " 自己的默认模型", dev, null, dev, "", Instant.now())));
        if (!same.model().endsWith(" 自己的默认模型")) {
            return java.util.Optional.of(same); // another model of the same account
        }
        return java.util.Optional.of(new com.superagent.core.task.TaskModelChoice(same.taskId(), same.seq(), same.by(),
                same.difficulty(), same.tier(), same.model(), same.cli(), same.judge(), same.candidates(),
                "评审在员工自己的电脑上跑，这台电脑上能用本机账号评审的只有 " + dev + "，它又列不出别的模型："
                        + "评审和开发是同一个模型。装上并登录另一个 CLI（Claude Code、Codex 或 Qoder），评审就会换成它。",
                same.createdAt()));
    }

    /** What a CLI's own model list calls its default picks: never a review's "other" model. */
    private static final Set<String> DEFAULT_MODELS = Set.of("auto", "fast", "default");

    private static com.superagent.core.task.TaskModelChoice onOwnSignIn(com.superagent.core.task.TaskModelChoice c) {
        if (c.model() == null || c.cli() == null) {
            return c;
        }
        return new com.superagent.core.task.TaskModelChoice(c.taskId(), c.seq(), c.by(), c.difficulty(), c.tier(),
                c.cli() + " 自己的默认模型", c.cli(), c.judge(), c.candidates(),
                "评审在员工自己的电脑上跑，用 " + c.cli() + "：本机登录的账号和它自己的默认模型，"
                        + "不用公司的 Key，所以不按公司的档位挑模型。",
                c.createdAt());
    }

    /** {@code preferred} when it's on {@code user}'s computer and runs on its own sign-in, else the first such CLI there. */
    private AgentType cliOnTheirComputer(String user, AgentType preferred) {
        if (placement == null) {
            return preferred;
        }
        List<String> there = placement.runnersOnTheirComputer(user);
        java.util.function.Predicate<AgentType> fits = t -> runners.containsKey(t) && runners.get(t).runsOnOwnSignIn()
                && there.contains(t.cliName());
        if (fits.test(preferred)) {
            return preferred;
        }
        return there.stream().map(AgentType::fromString).filter(fits).findFirst().orElse(preferred);
    }

    private static boolean taskModelMatches(com.superagent.core.task.TaskModelSelector.ModelOption option, String model, String cli) {
        return model.equals(option.model()) && cli.equalsIgnoreCase(option.cli());
    }

    /** The model a task runs on, for a person: none named runs on its CLI's own default (an employee's computer). */
    static String modelLabel(Task task) {
        if (task.model() != null) {
            return task.model();
        }
        return task.agentType() == null ? "CLI 自己的默认模型" : task.agentType().cliName() + " 自己的默认模型";
    }

    private com.superagent.core.task.TaskModelChoice ownComputerChoice(Task task, boolean named, Instant at) {
        String cli = task.agentType().cliName();
        return new com.superagent.core.task.TaskModelChoice(task.id(), 1, com.superagent.core.task.TaskModelChoice.BY_USER,
                null, null, task.model() == null ? cli + " 自己的默认模型" : task.model(), cli, null, null,
                task.model() == null
                        ? "在员工自己的电脑上跑，用" + (named ? "创建时指定的 " : "默认的 ") + cli + "，用本机登录账号的默认模型。"
                        : "在员工自己的电脑上跑，用 " + cli + " 执行任务允许的模型 " + task.model() + "。", at);
    }

    /** Every model that passed its check, per CLI: what the task could have run on. */
    private String runnableModels() {
        if (providers == null) {
            return null;
        }
        StringBuilder sb = new StringBuilder();
        for (AgentType type : runners.keySet()) {
            providers.storedModels(type.cliName()).stream().filter(com.superagent.api.provider.ProviderModelDto::canInfer)
                    .forEach(m -> sb.append(m.id()).append(" · ").append(type.cliName()).append("\n"));
        }
        return sb.isEmpty() ? null : sb.toString().stripTrailing();
    }

    private void recordChoice(com.superagent.core.task.TaskModelChoice choice) {
        if (choices == null) {
            return;
        }
        com.superagent.core.task.TaskModelChoice c = choice.purpose() == null
                ? choice.withPurpose(com.superagent.core.task.TaskModelChoice.FOR_TASK) : choice;
        if (c.rulesVersion() == null && selector != null) {
            try {
                c = c.withRulesVersion(selector.rulesVersion()); // which rules decided it, for comparing changes
            } catch (RuntimeException e) {
                log.warn("could not read the routing rules version: {}", e.getMessage());
            }
        }
        choices.save(c.withSeq(choices.list(c.taskId()).size() + 1));
    }

    /** The decisions about which model runs this task, oldest first. */
    public List<com.superagent.api.task.TaskModelChoiceDto> modelChoices(String id, String owner) {
        requireVisible(id, owner);
        return choices == null ? List.of() : choices.list(id).stream().map(c -> new com.superagent.api.task.TaskModelChoiceDto(
                c.seq(), c.by(), c.difficulty(), c.tier(), c.model(), c.cli(), c.judge(), c.candidates(), c.reasoning(),
                c.rulesVersion(),
                c.createdAt(), purposeOf(c))).toList();
    }

    /** The models available for explicit selection when creating a task (enabled, forTasks, runnable). */
    public List<java.util.Map<String, String>> taskModelOptions() {
        if (selector == null || selector.taskModels() == null) {
            return List.of();
        }
        return selector.taskModels().stream()
                .map(m -> java.util.Map.of("model", m.model(), "cli", m.cli()))
                .toList();
    }

    /** What a kept choice was for; rows saved before purposes were stored are told by their reasoning. */
    private static String purposeOf(com.superagent.core.task.TaskModelChoice c) {
        if (c.purpose() != null) {
            return c.purpose();
        }
        String r = c.reasoning() == null ? "" : c.reasoning();
        if (r.startsWith("规格用便宜模型写")) {
            return com.superagent.core.task.TaskModelChoice.FOR_SPEC;
        }
        if (r.startsWith("独立检查")) {
            return com.superagent.core.task.TaskModelChoice.FOR_CHECK;
        }
        if (r.startsWith("验证失败后的修复")) {
            return com.superagent.core.task.TaskModelChoice.FOR_FIX;
        }
        if (r.startsWith("审查和验收") || r.startsWith("审查：")) {
            return com.superagent.core.task.TaskModelChoice.FOR_REVIEW;
        }
        return com.superagent.core.task.TaskModelChoice.FOR_TASK;
    }

    /**
     * A task that failed on a model chosen for it moves up a tier and starts over, rather than failing: start cheap,
     * pay more only when it's needed. Not when the user picked the tier, nor once there's nothing stronger.
     */
    private boolean escalate(Task task, String error) {
        return escalate(task, error, null);
    }

    /** {@code why}: what the task's log says instead of "failed on …" (another round asked for, not a failure). */
    private boolean escalate(Task task, String error, String why) {
        if (selector == null || choices == null || !selector.enabled()) {
            return false;
        }
        List<com.superagent.core.task.TaskModelChoice> made = choices.list(task.id());
        if (made.isEmpty() || made.stream().anyMatch(c -> com.superagent.core.task.TaskModelChoice.BY_USER.equals(c.by()))) {
            return false;
        }
        if (made.get(made.size() - 1).refused()) {
            return false; // already told why it can't run
        }
        var up = selector.escalate(task, error == null ? "执行失败" : error).orElse(null);
        if (up != null && !up.refused() && com.superagent.core.task.TaskModelChoice.BY_FIXED.equals(up.by())
                && !runners.containsKey(AgentType.fromString(up.cli()))) {
            up = new com.superagent.core.task.TaskModelChoice(task.id(), 0, up.by(), null, null, null, null, null,
                    up.candidates(), up.reasoning() + "（但 " + up.model() + " 要用 " + up.cli()
                    + "，这里还不能用它执行任务；开启了固定模型，不改用其他模型，任务失败。）", up.createdAt());
        }
        if (up != null && up.refused()) {
            recordChoice(up);
            runStore.appendEvent(AgentEvent.of(task.id(), Long.MAX_VALUE, AgentEventType.SYSTEM, up.reasoning()));
            return false;
        }
        if (up == null || !runners.containsKey(AgentType.fromString(up.cli()))) {
            return false;
        }
        recordChoice(up);
        synchronized (schedulerLock) {
            TaskSessionPool.Session session = pool.sessionForTask(task.id());
            if (session != null) {
                pool.release(session);
            }
        }
        runStates.delete(task.id());
        boolean harnessed = harnessFor(task) != null; // a complex task's record doesn't make it resume mid-way
        runStore.appendEvent(AgentEvent.of(task.id(), Long.MAX_VALUE, AgentEventType.SYSTEM,
                (why != null ? why + "改用更强的 " + up.model() + " 接着做。"
                        : "在 " + task.model() + " 上失败，改用更贵的 " + up.model()
                        + (harnessed ? " 从出错的那一步接着做。" : " 从头重新执行。"))));
        Task again = task.requeuedOn(up.model(), AgentType.fromString(up.cli()), up.tier());
        tasks.save(again);
        publish(again, null);
        admitted.remove(task.id());
        log.info("task {} failed on {}: moving up to {}", task.id(), task.model(), up.model());
        Runnable wake = wakeScheduler;
        if (wake != null) {
            wake.run();
        } else {
            admit(again);
        }
        tryDispatch(task.createdBy());
        return true;
    }

    /**
     * Schedules a task onto a session: reuse an idle session (resuming its context),
     * else a new one under the per-owner parallel cap, else queue until a slot frees.
     */
    // --- human tasks and the merge gate ---

    /** Hands a project task to a person (or back to an agent). Only the project's owner may do it. */
    public TaskDto assign(String id, String actor, AssigneeType type, String userId) {
        Task t = tasks.findTask(id).orElseThrow(() -> new NotFoundException("Task not found: " + id));
        String projectId = projects == null ? null : projects.projectOfTask(id).orElse(null);
        if (projectId == null) {
            throw new IllegalArgumentException("只有项目里的任务可以派给执行者");
        }
        if (!projects.owns(projectId, actor)) {
            throw new ForbiddenException("只有项目负责人可以派活");
        }
        if (projects.projectArchived(projectId)) {
            throw new ConflictException("项目已归档");
        }
        if (t.status() != TaskStatus.PENDING || t.workspaceDir() != null) {
            throw new ConflictException("任务已经开始，不能再改执行者");
        }
        if (type == null) {
            throw new IllegalArgumentException("执行者类型要填");
        }
        if (type == AssigneeType.USER) {
            if (userId == null || userId.isBlank()) {
                throw new IllegalArgumentException("要指定执行人");
            }
            if (!projects.member(projectId, userId)) {
                throw new IllegalArgumentException("这个人不在项目里");
            }
            return toDto(tasks.save(t.assignedTo(type, userId, HumanTaskState.ASSIGNED)));
        }
        return toDto(tasks.save(t.assignedTo(type, null, null)));
    }

    private Task requireHuman(String id, String user) {
        Task t = tasks.findTask(id).orElseThrow(() -> new NotFoundException("Task not found: " + id));
        if (t.assigneeType() != AssigneeType.USER || !java.util.Objects.equals(t.assigneeUserId(), user)) {
            throw new NotFoundException("Task not found: " + id);
        }
        if (!access.permits(user, t, TaskPermissions.USE)) {
            throw new TaskForbiddenException("公司的权限设置不允许你操作这个任务");
        }
        String projectId = projects == null ? null : projects.projectOfTask(id).orElse(null);
        if (projectId != null && projects.projectArchived(projectId)) {
            throw new ConflictException("项目已归档");
        }
        return t;
    }

    public TaskDto accept(String id, String user) {
        Task t = requireHuman(id, user);
        if (t.humanState() != HumanTaskState.ASSIGNED) {
            throw new ConflictException("任务不是待接受状态");
        }
        Task saved = tasks.save(t.withHumanState(HumanTaskState.ACCEPTED).withError(null));
        recordQuality(id, com.superagent.core.observability.QualityType.USER_ACCEPT, 1, "USER");
        auditHumanTask(user, "task.human.accept", saved, null);
        return toDto(saved);
    }

    /** A user's verdict on a delivered task; it only records the signal, the task itself is unchanged. */
    public TaskDto feedback(String id, String user, boolean accepted) {
        Task t = tasks.findTask(id).orElseThrow(() -> new NotFoundException("Task not found: " + id));
        if (!user.equals(t.createdBy())) {
            throw new NotFoundException("Task not found: " + id);
        }
        recordQuality(id, com.superagent.core.observability.QualityType.USER_ACCEPT, accepted ? 1 : 0, "USER");
        recordQuality(id, com.superagent.core.observability.QualityType.USER_EDIT, accepted ? 0 : 1, "USER");
        return toDto(t);
    }

    public TaskDto reject(String id, String user, String reason) {
        Task t = requireHuman(id, user);
        if (t.humanState() != HumanTaskState.ASSIGNED) {
            throw new ConflictException("任务不是待接受状态");
        }
        if (reason == null || reason.isBlank()) {
            throw new IllegalArgumentException("拒绝要说明原因");
        }
        Task saved = tasks.save(t.withHumanState(HumanTaskState.REJECTED).withError(reason));
        recordQuality(id, com.superagent.core.observability.QualityType.USER_EDIT, 1, "USER");
        auditHumanTask(user, "task.human.reject", saved, reason);
        return toDto(saved);
    }

    public TaskDto block(String id, String user, String reason) {
        Task t = requireHuman(id, user);
        if (t.humanState() != HumanTaskState.ACCEPTED) {
            throw new ConflictException("任务不是进行中状态");
        }
        if (reason == null || reason.isBlank()) {
            throw new IllegalArgumentException("阻塞要说明原因");
        }
        Task saved = tasks.save(t.withHumanState(HumanTaskState.BLOCKED).withError(reason));
        auditHumanTask(user, "task.human.block", saved, reason);
        return toDto(saved);
    }

    public TaskDto complete(String id, String user, String note) {
        Task t = requireHuman(id, user);
        if (t.humanState() != HumanTaskState.ACCEPTED && t.humanState() != HumanTaskState.BLOCKED) {
            throw new ConflictException("任务不是进行中状态");
        }
        Task done = t.finished(TaskStatus.DONE, 100, note == null || note.isBlank() ? null : note)
                .withHumanState(HumanTaskState.DONE);
        if (memoryHook != null) {
            memoryHook.taskFinished(t.id());
        }
        Task saved = tasks.save(done);
        auditHumanTask(user, "task.human.complete", saved, note);
        return toDto(saved);
    }

    private void auditHumanTask(String user, String action, Task task, String detail) {
        if (audit != null) {
            audit.record(user, action, "task", task.id(), task.title(),
                    detail == null || detail.isBlank() ? null : detail.strip());
        }
    }

    /** The person's open human tasks across every project, newest first. */
    public List<TaskDto> myProjectTasks(String user) {
        if (user == null) {
            return List.of();
        }
        java.util.Set<HumanTaskState> open = java.util.Set.of(HumanTaskState.ASSIGNED, HumanTaskState.ACCEPTED,
                HumanTaskState.BLOCKED);
        return tasks.listTasks().stream()
                .filter(t -> t.assigneeType() == AssigneeType.USER && user.equals(t.assigneeUserId())
                        && open.contains(t.humanState()) && access.permits(user, t, TaskPermissions.VIEW))
                .sorted(Comparator.comparing(Task::updatedAt, Comparator.nullsLast(Comparator.reverseOrder())))
                .map(this::toDto).toList();
    }

    /** Coding tasks waiting for a person to merge; owner or reviewer only. */
    public List<TaskDto> reviewQueue(String projectId, String user) {
        if (projects == null || !projects.canMerge(projectId, user)) {
            throw new ForbiddenException("只有负责人或评审人可以看待合并的任务");
        }
        java.util.Set<String> wanted = new java.util.HashSet<>(
                projects.itemsInProject(projectId, com.superagent.core.project.ProjectItemKind.TASK, user));
        return tasks.listTasks().stream()
                .filter(t -> wanted.contains(t.id()) && t.mergeState() == MergeState.PENDING)
                .sorted(Comparator.comparing(Task::updatedAt, Comparator.nullsLast(Comparator.reverseOrder())))
                .map(this::toDto).toList();
    }

    /**
     * The person's yes on a coding task's delivery: recorded, then the task goes on and performs it (merge back into
     * the branch, or push and open a PR). A reply can't stand in for it — the flow only delivers once this says MERGED.
     */
    private com.superagent.core.audit.AuditRecorder audit; // null in tests: nothing recorded

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setAudit(com.superagent.core.audit.AuditRecorder audit) {
        this.audit = audit;
    }

    public TaskDto approveMerge(String id, String user, String note) {
        synchronized (schedulerLock) { // checking the task and moving it on is one step
            Task t = mergeable(id, user);
            Task approved = tasks.save(t.withMergeState(MergeState.MERGED, t.mergeRequestedAt(), user,
                    java.time.Instant.now(), blankToNull(note)));
            if (audit != null) {
                audit.record(user, "task.merge.approve", "task", id, t.title(),
                        "approved merge" + (blankToNull(note) == null ? "" : ": " + note.strip()));
            }
            runStore.appendEvent(AgentEvent.of(id, Long.MAX_VALUE, AgentEventType.SYSTEM,
                    user + " 确认了合并" + (blankToNull(note) == null ? "" : "：" + note.strip()) + "，接着交付。"));
            send(approved, approved.createdBy(), "继续", List.of(), List.of());
            return toDto(approved);
        }
    }

    /** The person sends the delivery back: the developer fixes what they said, and the task is reviewed and delivered again. */
    public TaskDto rejectMerge(String id, String user, String reason) {
        synchronized (schedulerLock) {
            Task t = mergeable(id, user);
            if (reason == null || reason.isBlank()) {
                throw new IllegalArgumentException("退回要说明原因");
            }
            Task rejected = tasks.save(t.withMergeState(MergeState.REJECTED, t.mergeRequestedAt(), user,
                    java.time.Instant.now(), reason.strip()));
            if (audit != null) {
                audit.record(user, "task.merge.reject", "task", id, t.title(), "rejected: " + reason.strip());
            }
            runStore.appendEvent(AgentEvent.of(id, Long.MAX_VALUE, AgentEventType.SYSTEM,
                    user + " 退回了这次交付，要先改：" + reason.strip()));
            send(rejected, rejected.createdBy(), reason.strip(), List.of(), List.of());
            return toDto(rejected);
        }
    }

    private Task mergeable(String id, String user) {
        Task t = tasks.findTask(id).orElseThrow(() -> new NotFoundException("Task not found: " + id));
        String projectId = projects == null ? null : projects.projectOfTask(id).orElse(null);
        if (projectId == null || !projects.canMerge(projectId, user)) {
            throw new ForbiddenException("只有负责人或评审人可以合并");
        }
        if (projects.projectArchived(projectId)) {
            throw new ConflictException("项目已归档");
        }
        if (t.mergeState() != MergeState.PENDING) {
            throw new ConflictException("这个任务不在待合并状态");
        }
        return t;
    }

    /** Whether a task set off through {@code via} for {@code repo} asks a person to merge: its project repository's role. */
    private boolean humanMergeRepo(String repo, String via, String owner) {
        if (projects == null || via == null) {
            return false;
        }
        String projectId = projects.projectOfAgent(via).orElse(null);
        ProjectRepo repoOf = projectId == null ? null
                : projectRepo(projects.reposOfAgent(via), projectId, repo, owner);
        return repoOf != null && repoOf.humanMerge();
    }

    /** The project repository {@code repo} names (its location, or where {@code owner} keeps it); null when none does. */
    private ProjectRepo projectRepo(List<ProjectRepo> repos, String projectId, String repo, String owner) {
        if (projects == null || repo == null) {
            return null;
        }
        for (ProjectRepo r : repos) {
            boolean location = sameRepoLocation(r.location(), repo);
            boolean theirCheckout = projectId != null && projects.localRepoPath(projectId, r.location(), owner)
                    .filter(p -> sameRepoLocation(p, repo)).isPresent();
            if (location || theirCheckout) {
                return r;
            }
        }
        return null;
    }

    /** {@code https://host/a/b.git} and {@code https://host/a/b/} are one repository (as the project module has it). */
    private static boolean sameRepoLocation(String a, String b) {
        if (a == null || b == null) {
            return false;
        }
        java.util.function.UnaryOperator<String> plain = x -> x.strip().replaceAll("/+$", "")
                .replaceAll("(?i)\\.git$", "").toLowerCase(Locale.ROOT);
        return plain.apply(a).equals(plain.apply(b));
    }

    /**
     * A coding task stopped for a person to merge joins the review queue, and one that stopped for any other reason
     * leaves it: the queue holds what really waits for someone.
     */
    private Task mergeGate(Task t, TaskStatus status) {
        if (status != TaskStatus.NEEDS_CONFIRMATION) {
            return t.mergeState() == MergeState.PENDING ? t.withMergeState(MergeState.NONE, null, null, null, null) : t;
        }
        var state = harnessState(t.id()).orElse(null);
        if (state == null || !com.superagent.core.advancement.WaitKind.MERGE_APPROVAL.name().equals(state.waitKind)
                || t.mergeState() == MergeState.PENDING) {
            return t;
        }
        return t.withMergeState(MergeState.PENDING, java.time.Instant.now(), null, null, null);
    }

    private void schedule(Task task) {
        if (task.assigneeType() != AssigneeType.AGENT) {
            return; // a person's task never enters the run pool
        }
        synchronized (schedulerLock) {
            TaskSessionPool.Lease lease;
            try {
                lease = pool.acquire(task.createdBy(), task.agentType(), task.id(), task.model());
            } catch (com.superagent.core.error.BusyException e) {
                noMachineYet(task, e);
                return;
            }
            if (lease != null) {
                assignAndRun(task, lease, task.brief(), true);
            } else {
                queues.computeIfAbsent(task.createdBy(), k -> new ArrayDeque<>())
                        .addLast(new QueuedRun(task.id(), task.brief(), true, null));
                log.info("task {} queued (owner {} at parallel cap)", task.id(), task.createdBy());
            }
        }
    }

    /** Since when each task has found no machine to run on (this process's view: a restart starts the count again). */
    private final Map<String, Instant> waitingForMachine = new java.util.concurrent.ConcurrentHashMap<>();
    /** Tasks on a repository on their owner's computer already told it is taking long (once each). */
    private final java.util.Set<String> remindedLongWait = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /**
     * No machine can take the task now (v0.4 §7): it stays pending and is tried again on every pass (so a computer
     * coming online starts it), saying why once. One set to run on its owner's computer moves to the cloud when that
     * has stayed offline longer than they wait ({@link com.superagent.worker.hub.RunLocations#offlineWait}; zero: for
     * good), except one on a repository on their computer: that can only be done there, so it only reminds them.
     * Call under schedulerLock.
     */
    private void noMachineYet(Task task, com.superagent.core.error.BusyException e) {
        admitted.remove(task.id()); // the next pass admits it again
        Instant now = Instant.now();
        boolean first = waitingForMachine.putIfAbsent(task.id(), now) == null;
        Instant since = waitingForMachine.get(task.id());
        boolean mine = e instanceof com.superagent.worker.hub.MyComputerOfflineException && runLocations != null;
        java.time.Duration wait = mine ? runLocations.offlineWait(task.createdBy()) : java.time.Duration.ZERO;
        boolean staysThere = mine && onTheirOwnRepository(task);
        boolean overdue = mine && !wait.isZero() && !now.isBefore(since.plus(wait));
        if (staysThere && overdue && remindedLongWait.add(task.id())) {
            say(task, "你的电脑过了 " + humanWait(wait) + "还没上线。这个任务用的是你电脑上的代码仓库，不能改到云端：继续等它上线；"
                    + "不需要了可以停止这个任务。");
        }
        if (mine && !staysThere && overdue) {
            runLocations.moveTaskToCloud(task.id());
            waitingForMachine.remove(task.id());
            say(task, "你的电脑过了 " + humanWait(wait) + "还没上线：这个任务改到云端跑。");
            log.info("task {}: its owner's computer stayed offline {}; it runs in the cloud", task.id(), wait);
            Runnable wake = wakeScheduler;
            if (wake != null) {
                wake.run();
            }
            return;
        }
        if (first) {
            say(task, e.getMessage() + (!mine ? "。任务先排队，有机器能接时自动开始。"
                    : staysThere ? "。这个任务用的是你电脑上的代码仓库，只能在你的电脑上做：先排队，电脑上线后自动开始。"
                    : wait.isZero() ? "。任务先排队，电脑上线后自动开始（你设了一直等）。"
                    : "。任务先排队，电脑上线后自动开始；" + humanWait(wait) + "内还没上线就改到云端跑。"));
            log.info("task {} waits for a machine: {}", task.id(), e.getMessage());
        }
    }

    private void say(Task task, String text) {
        runStore.appendEvent(AgentEvent.of(task.id(), Long.MAX_VALUE, AgentEventType.SYSTEM, text));
        publish(task, null);
    }

    /** A repository on its owner's own computer (a path, not an address): only that computer has it. */
    static boolean onTheirOwnRepository(Task task) {
        return onSomeonesComputer(task.repo());
    }

    /** A repository given as a path, not a git address: it's on the machine of whoever gave it. */
    static boolean onSomeonesComputer(String repo) {
        return repo != null && !repo.isBlank() && !repo.contains("://") && !repo.startsWith("git@");
    }

    private static String humanWait(java.time.Duration wait) {
        long minutes = wait.toMinutes();
        return minutes % 60 == 0 ? minutes / 60 + " 小时" : minutes + " 分钟";
    }

    /** Binds the task to the leased session's workspace, marks it RUNNING, and runs the turn. Call under schedulerLock. */
    private void assignAndRun(Task task, TaskSessionPool.Lease lease, String prompt, boolean wrapBrief) {
        waitingForMachine.remove(task.id());
        remindedLongWait.remove(task.id());
        TaskSessionPool.Session session = lease.session();
        Task running = task.withWorkspaceDir(session.workspaceDir).started();
        tasks.save(running);
        if (!session.id.equals(deriveSessionId(running))) {
            runStates.save(TaskRunState.initial(running.id(), session.id)); // its conversation isn't named after the workspace
        }
        executor.execute(TenantContext.wrap(() -> run(running, prompt, session.id, lease.firstTurn(), wrapBrief)));
    }

    /** When a session frees up, run every queued task for that owner that can now get its session. */
    private void tryDispatch(String owner) {
        synchronized (schedulerLock) {
            Deque<QueuedRun> q = queues.get(owner);
            if (q == null) {
                return;
            }
            for (java.util.Iterator<QueuedRun> it = q.iterator(); it.hasNext(); ) {
                QueuedRun run = it.next();
                Task task = tasks.findTask(run.taskId())
                        .filter(t -> t.status() != TaskStatus.DELETED).orElse(null);
                if (task == null) {
                    it.remove();
                    continue;
                }
                if (run.sessionId() != null) {
                    // Pinned steering run: only its own session will do; skip it while that session is busy.
                    TaskSessionPool.Lease lease =
                            pool.acquireSession(owner, task.agentType(), task.id(), run.sessionId(), task.workspaceDir());
                    if (lease != null) {
                        it.remove();
                        if (run.wrapBrief()) {
                            pickUp(task, lease);
                        } else {
                            resumeRun(task, lease, run.prompt());
                        }
                    }
                } else {
                    TaskSessionPool.Lease lease;
                    try {
                        lease = pool.acquire(owner, task.agentType(), run.taskId(), task.model());
                    } catch (com.superagent.core.error.BusyException e) {
                        noMachineYet(task, e);
                        continue; // stays queued: tried again on the next dispatch
                    }
                    if (lease == null) {
                        continue; // no idle session of this CLI and at the cap; another CLI's run may still fit
                    }
                    it.remove();
                    assignAndRun(task, lease, run.prompt(), run.wrapBrief());
                }
            }
        }
    }

    /**
     * Steers a task that isn't running: answers a confirmation or follows up on a finished
     * or failed run. Always continues in the task's OWN agent session (same conversation
     * via {@code --resume}, same workspace) — never a fresh or borrowed one; if another task
     * currently holds that session, the steering run queues until it frees.
     */
    public void sendMessage(String id, String owner, String content) {
        sendMessage(id, owner, content, List.of(), List.of());
    }

    /** {@code fileIds}: files the user uploaded for this message (see FileService#upload); they go into the workspace. */
    public void sendMessage(String id, String owner, String text, List<ImageUploadDto> uploads, List<String> fileIds) {
        reply(id, owner, null, text, uploads, fileIds);
    }

    /**
     * Answers the question {@code questionId} ({@link #cards}): refused when the task no longer asks it, so a yes given
     * somewhere else a moment ago, or to an earlier version of the spec, never counts. Null: no particular question.
     */
    public void reply(String id, String owner, String questionId, String text, List<ImageUploadDto> uploads, List<String> fileIds) {
        synchronized (schedulerLock) { // checking the question and moving the task on is one step
            Task task = requireCollaborator(id, owner);
            if (questionId != null) {
                com.superagent.api.task.TaskCardDto.Question q = questionOf(task);
                if (q == null || !q.id().equals(questionId)) {
                    throw new TaskQuestionChangedException(q == null);
                }
            }
            boolean confirming = task.status() == TaskStatus.NEEDS_CONFIRMATION;
            if (confirming) {
                requireConfirmer(task, owner);
            }
            send(task, owner, text, uploads, fileIds);
            if (confirming && audit != null) {
                audit.record(owner, "task.confirm", "task", task.id(), task.title(),
                        questionId == null ? "answered" : "question=" + questionId);
            }
        }
    }

    /**
     * A project task that waits on a person is confirmed by the project owner, the member who started it, or the
     * member it is assigned to; other members follow it but do not answer for them (docs/superagent-project.html §8).
     */
    private void requireConfirmer(Task task, String user) {
        String project = projectOf(task);
        if (project == null) {
            return;
        }
        boolean related = projects.owns(project, user)
                || (user != null && (user.equals(task.createdBy())
                || (task.assigneeType() == AssigneeType.USER && user.equals(task.assigneeUserId()))));
        if (!related) {
            throw new TaskForbiddenException("只有项目负责人、任务发起人或执行人才能确认这个任务");
        }
    }

    /** What the task waits for its owner to say; null when it doesn't. */
    com.superagent.api.task.TaskCardDto.Question questionOf(Task task) {
        boolean stopped = task.status() == TaskStatus.NEEDS_CONFIRMATION || task.status() == TaskStatus.ERROR;
        return !stopped ? null : TaskQuestions.of(task, harnessState(task.id()).orElse(null),
                () -> runStore.listMessages(task.id()), task.status() == TaskStatus.ERROR && finished(task));
    }

    /** As {@link #questionOf}, for its owner. */
    com.superagent.api.task.TaskCardDto.Question askedOf(String id, String owner) {
        return questionOf(require(id, owner));
    }

    /**
     * The user's own words, said in a chat about this task. {@code note}: what the chat's model adds, which never
     * stands for the user; a yes goes alone, and not while the rest of the message takes it back.
     */
    void replyInWords(String id, String owner, String questionId, UserWords words, String note) {
        Task task = require(id, owner);
        com.superagent.plugin.api.TaskHarness harness = harnesses.get(task.flow());
        boolean flow = harness != null;
        boolean approving = flow && harness.approvesReply(words.text());
        boolean noted = flow && harnessState(id).filter(s -> harness.takesUserNote(s.waitingOn)).isPresent();
        if (flow && (approving || !noted) && words.rest().stream().anyMatch(harness::holdsRequirement)) {
            throw new IllegalArgumentException("用户这条消息里还有别的要求或疑问，不能只把同意的那句转过去。先问清楚他是不是现在就要继续。");
        }
        reply(id, owner, questionId, noted && !approving && note != null ? words.text() + "\n\n（以上是用户的原话。以下是对话里的 Agent 补充的，只供参考：" + note + "）"
                : words.text(), List.of(), List.of());
    }

    /** A message a model wrote itself: never an answer to a coding task, whose confirmations are the user's own. */
    void messageFromAgent(String id, String owner, String content) {
        Task task = require(id, owner);
        if (harnesses.containsKey(task.flow()) && task.status() == TaskStatus.NEEDS_CONFIRMATION) {
            throw new IllegalArgumentException("这个任务在等用户确认，只能用 task_reply 转用户的原话，不能由你来写。");
        }
        sendMessage(id, owner, content);
    }

    // --- advancement: what SuperAgent does about a task that waits on its owner ---

    /** A task stopped for its owner, and why. {@code retryReply}: what sends the stopped step round again (may be null). */
    public record WaitingTask(Task task, String projectId, com.superagent.api.task.TaskCardDto.Question question,
                              com.superagent.core.advancement.WaitKind kind, String retryReply, String step) {
    }

    /**
     * Every task in the current company that waits on its owner's answer. Not a task held back before it started (a
     * confirmation taken back: that one is the person's), nor one that runs on its own (it never waits).
     */
    public List<WaitingTask> waitingTasks() {
        List<WaitingTask> out = new ArrayList<>();
        for (Task t : tasks.listTasks()) {
            if (t.status() != TaskStatus.NEEDS_CONFIRMATION || t.workspaceDir() == null || onItsOwn(t)) {
                continue;
            }
            com.superagent.api.task.TaskCardDto.Question q = questionOf(t);
            if (q == null) {
                continue;
            }
            var state = harnessState(t.id()).orElse(null);
            com.superagent.core.advancement.WaitKind kind = state == null ? com.superagent.core.advancement.WaitKind.QUESTION
                    : java.util.Optional.ofNullable(com.superagent.core.advancement.WaitKind.parse(state.waitKind))
                            .orElse(com.superagent.core.advancement.WaitKind.BLOCKED);
            var step = state == null ? null : state.current();
            out.add(new WaitingTask(t, projects == null ? null : projects.projectOfTask(t.id()).orElse(null), q, kind,
                    state == null ? null : state.retryReply, step == null ? null : step.name));
        }
        return out;
    }

    /**
     * Tasks that failed for good — the retry budget is spent and no model upgrade is left — and now wait on their
     * owner. SuperAgent takes these as {@link com.superagent.core.advancement.WaitKind#FAILED}: it does not spend
     * another round, it explains what was tried and hands back a suggestion with the failure.
     */
    public List<WaitingTask> failedTasks() {
        List<WaitingTask> out = new ArrayList<>();
        for (Task t : tasks.listTasks()) {
            if (t.status() != TaskStatus.ERROR || t.workspaceDir() == null || onItsOwn(t)) {
                continue;
            }
            var run = runStates.find(t.id()).orElse(null);
            if (run == null || run.attemptCount() < MAX_ATTEMPTS) {
                continue; // still inside the retry budget: the task service is driving it
            }
            String error = t.error() == null || t.error().isBlank() ? "未知错误" : t.error();
            var step = harnessState(t.id()).orElse(null);
            // The same final failure hands over once; a different failure is a new thing to explain.
            String questionId = "failed:" + Integer.toHexString(error.replaceAll("\\s+", " ").trim().hashCode());
            out.add(new WaitingTask(t, projects == null ? null : projects.projectOfTask(t.id()).orElse(null),
                    new com.superagent.api.task.TaskCardDto.Question(questionId,
                            error + "（已重试 " + run.attemptCount() + " 次）", run.updatedAt()),
                    com.superagent.core.advancement.WaitKind.FAILED, null,
                    step == null || step.current() == null ? null : step.current().name));
        }
        return out;
    }
    public String requirementText(String taskId) {
        return requirementLinks == null ? null : requirementLinks.textOf(taskId).orElse(null);
    }

    /** The task's last messages, oldest first: what was said around its question. */
    public List<ChatMessage> recentMessages(String taskId, int limit) {
        List<ChatMessage> all = runStore.listMessages(taskId);
        return all.subList(Math.max(0, all.size() - limit), all.size());
    }

    /**
     * SuperAgent answers {@code questionId} in the owner's place (by the owner's rule): the task's log says so, then the
     * answer goes on as the owner's reply would. Refused (TaskQuestionChangedException) once the task asks something else.
     */
    public void answerFor(String id, String owner, String questionId, String text, String note) {
        synchronized (schedulerLock) {
            Task task = require(id, owner);
            com.superagent.api.task.TaskCardDto.Question q = questionOf(task);
            if (q == null || !q.id().equals(questionId)) {
                throw new TaskQuestionChangedException(q == null);
            }
            runStore.appendEvent(AgentEvent.of(id, Long.MAX_VALUE, AgentEventType.SYSTEM, note));
            send(task, owner, text, List.of(), List.of());
        }
    }

    /**
     * The stopped step goes round once more on a stronger model: the task is requeued on it and starts with
     * {@code retryReply} at the step it stopped on. False, with nothing changed, when there is no stronger model to move
     * to (the owner picked the model, it is the top one, or routing is off).
     */
    public boolean retryStronger(String id, String owner, String questionId, String retryReply, String why) {
        synchronized (schedulerLock) {
            Task task = require(id, owner);
            com.superagent.api.task.TaskCardDto.Question q = questionOf(task);
            if (q == null || !q.id().equals(questionId)) {
                throw new TaskQuestionChangedException(q == null);
            }
            var state = harnessState(id).orElse(null);
            if (state == null || retryReply == null) {
                return false;
            }
            state.pendingReply = retryReply;
            saveHarness(id, state);
            if (escalate(task, why, why)) {
                return true;
            }
            state.pendingReply = null;
            saveHarness(id, state);
            return false;
        }
    }

    /** How these tasks stand, those {@code user} may see; what one waits for is shown to its owner only. */
    public List<com.superagent.api.task.TaskCardDto> cards(java.util.Collection<String> ids, String user) {
        return ids.stream().distinct().limit(MAX_CARDS).map(id -> visible(id, user)).flatMap(java.util.Optional::stream)
                .map(t -> card(t, user)).toList();
    }

    private static final int MAX_CARDS = 200;

    private com.superagent.api.task.TaskCardDto card(Task t, String user) {
        boolean mine = user.equals(t.createdBy());
        boolean over = t.status() == TaskStatus.DONE || t.status() == TaskStatus.STOPPED;
        var step = over ? null : harnessState(t.id()).map(com.superagent.plugin.api.HarnessState::current).orElse(null);
        return new com.superagent.api.task.TaskCardDto(t.id(), t.title(), t.status().name().toLowerCase(Locale.ROOT),
                t.status() == TaskStatus.ERROR && !finished(t), step == null ? null : step.name, t.progress(), t.createdBy(), mine,
                t.updatedAt(), mine ? questionOf(t) : null);
    }

    /** Call under schedulerLock. */
    private void send(Task task, String owner, String text, List<ImageUploadDto> uploads, List<String> fileIds) {
        String id = task.id();
        if (task.status() == TaskStatus.ERROR && bareRetry(text)) {
            com.superagent.plugin.api.HarnessState.Step failed = harnessState(id).map(s -> s.current()).orElse(null);
            if (failed != null && failed.failedRetries >= 1) {
                // The same words already sent it round once and it failed the same way: only new information can help.
                throw new ConflictException("这一步上次用同样的回复重试过，失败原因没变：\n" + failed.note
                        + "\n\n说明你改好了什么（比如「写入权限已恢复」）或者要改什么，再回；同样的回复不会再一次跑。");
            }
        }
        if (task.status() == TaskStatus.NEEDS_CONFIRMATION && task.workspaceDir() == null) {
            // Held before it started (a confirmation taken back): the owner's yes lets it go.
            Task pending = task.withStatus(TaskStatus.PENDING);
            tasks.save(pending);
            publish(pending, null);
            Runnable wake = wakeScheduler;
            if (wake != null) {
                wake.run();
            } else {
                admit(pending);
            }
            return;
        }
        if (task.status() == TaskStatus.RUNNING || task.workspaceDir() == null) {
            throw new TaskBusyException(id); // running, or queued and never started
        }
        String sessionId = boundSessionId(task);
        Deque<QueuedRun> q = queues.get(task.createdBy());
        if (q != null && q.stream().anyMatch(r -> r.taskId().equals(id))) {
            throw new TaskBusyException(id); // a steering run is already waiting for this session
        }
        String messageId = UUID.randomUUID().toString();
        List<ImageAttachment> attached = new ArrayList<>(images.save(id, messageId, uploads));
        FileService.Delivered delivered = fileIds == null || fileIds.isEmpty() || files == null ? null
                : FileService.deliver(files.attach(fileIds, owner, id, messageId));
        if (delivered != null) {
            attached.addAll(delivered.images());
        }
        runStore.appendMessage(new ChatMessage(messageId, id,
                MessageRole.USER, text == null ? "" : text, Instant.now()));
        if (files != null) {
            String agentId = taskAgents == null ? null : taskAgents.agentOf(id).orElse(null);
            files.saveLinks(owner, agentId, id, id, messageId, text); // links are resources too
        }
        if (!attached.isEmpty()) {
            nextTurnImages.put(id, attached);
        }
        String content = withNote(agentPrompt(text, attached), delivered);
        TaskSessionPool.Lease lease = pool.acquireSession(task.createdBy(), task.agentType(), id, sessionId, task.workspaceDir());
        if (lease != null) {
            resumeRun(task, lease, content);
        } else {
            // PENDING while waiting; if a restart drops the in-memory queue, the check above
            // no longer finds it and the user can simply send again.
            tasks.save(task.withStatus(TaskStatus.PENDING));
            queues.computeIfAbsent(task.createdBy(), k -> new ArrayDeque<>())
                    .addLast(new QueuedRun(id, content, false, sessionId));
            log.info("task {} steering queued: its session {} is held by another task", id, sessionId);
        }
    }

    /** A reply that only says "go on" (the page's confirm button included): it carries no new information. */
    static boolean bareRetry(String text) {
        if (text == null) {
            return false;
        }
        String t = text.strip().toLowerCase(java.util.Locale.ROOT)
                .replaceAll("[\\p{Punct}\\s，。！？、；：…“”‘’]", "");
        return java.util.Set.of("确认", "继续", "重试", "同意", "可以", "好的", "好", "ok", "okay", "yes", "retry",
                "continue", "确认按你的方案继续执行", "confirmedgoaheadasyouproposed").contains(t);
    }

    private static String withNote(String prompt, FileService.Delivered delivered) {
        return delivered == null ? prompt : prompt + "\n\n" + delivered.note();
    }

    /** The prompt to run for a user message: an image-only message still needs some text for the CLI. */
    private static String agentPrompt(String text, List<ImageAttachment> attached) {
        boolean blank = text == null || text.isBlank();
        return blank && !attached.isEmpty() ? ImageAttachmentStore.IMAGE_ONLY_PROMPT : (text == null ? "" : text);
    }

    /**
     * The owner's "continue" on a failed or stopped task: the same task goes on in its own conversation and workspace
     * from the step it stopped on, with a fresh retry budget. Nothing done so far is redone.
     */
    public TaskDto resume(String id, String owner) {
        Task task = requireCollaborator(id, owner);
        if (task.status() != TaskStatus.ERROR && task.status() != TaskStatus.STOPPED) {
            throw new IllegalArgumentException("只有失败或已停止的任务能继续");
        }
        if (task.workspaceDir() == null) { // stopped before it ever started: back in the queue
            Task pending = task.withStatus(TaskStatus.PENDING);
            tasks.save(pending);
            publish(pending, null);
            Runnable wake = wakeScheduler;
            if (wake != null) {
                wake.run();
            } else {
                admit(pending);
            }
            return status(id, owner);
        }
        synchronized (schedulerLock) {
            Deque<QueuedRun> q = queues.get(task.createdBy());
            if (q != null && q.stream().anyMatch(r -> r.taskId().equals(id))) {
                throw new TaskBusyException(id);
            }
            String sessionId = boundSessionId(task);
            runStates.save(TaskRunState.initial(id, sessionId));
            runStore.appendEvent(AgentEvent.of(id, Long.MAX_VALUE, AgentEventType.SYSTEM, "继续执行，从停下的地方接着做。"));
            TaskSessionPool.Lease lease = pool.acquireSession(task.createdBy(), task.agentType(), id, sessionId, task.workspaceDir());
            if (lease != null) {
                pickUp(task, lease);
            } else {
                tasks.save(task.withStatus(TaskStatus.PENDING));
                queues.computeIfAbsent(task.createdBy(), k -> new ArrayDeque<>())
                        .addLast(new QueuedRun(id, null, true, sessionId));
            }
        }
        return status(id, owner);
    }

    /** Runs a task on from where it stopped, in the leased session. Call under schedulerLock. */
    private void pickUp(Task task, TaskSessionPool.Lease lease) {
        lease.session().model = task.model();
        Task running = task.withStatus(TaskStatus.RUNNING);
        tasks.save(running);
        publish(running, null);
        String sessionId = lease.session().id;
        boolean fresh = lease.firstTurn();
        executor.execute(TenantContext.wrap(() -> recoverRun(running, sessionId, fresh)));
    }

    /** Continues a task in the leased session, keeping its workspace and start time. Call under schedulerLock. */
    private void resumeRun(Task task, TaskSessionPool.Lease lease, String prompt) {
        lease.session().model = task.model();
        Task running = task.withStatus(TaskStatus.RUNNING);
        tasks.save(running);
        publish(running, null);
        String sessionId = lease.session().id;
        boolean firstTurn = lease.firstTurn();
        executor.execute(TenantContext.wrap(() -> run(running, prompt, sessionId, firstTurn, false)));
    }

    /**
     * The task's chosen model, else the configured default — which is a Claude model name
     * (shared with chat), so it only applies to Claude; other CLIs fall back to their own default.
     */
    private String effectiveModel(Task task) {
        if (task.model() != null) {
            return task.model();
        }
        if (task.agentType() == AgentType.CLAUDE) {
            return defaultModel;
        }
        // Kimi and Qwen need a model named; any CLI does better with one the probe saw answer than none.
        return providers == null || task.agentType() == AgentType.CODEX ? null
                : providers.storedModels(task.agentType().cliName()).stream()
                        .filter(com.superagent.api.provider.ProviderModelDto::canInfer)
                        .map(com.superagent.api.provider.ProviderModelDto::id).findFirst().orElse(null);
    }

    /**
     * The agent session a task runs in. A watchdog rotation records the new id in run-state;
     * otherwise it is the session the task was first scheduled on, whose workspace directory
     * is named after it (see TaskSessionPool).
     */
    private String boundSessionId(Task task) {
        return runStates.find(task.id())
                .map(TaskRunState::agentSessionId)
                .filter(s -> s != null && !s.isBlank())
                .orElseGet(() -> deriveSessionId(task));
    }

    public void stop(String id, String owner) {
        Task waiting = requireStopper(id, owner);
        if (splits(waiting)) {
            children(id).stream().filter(k -> !finished(k)).forEach(k -> stop(k.id(), owner));
            if (waiting.status() == TaskStatus.WAITING) {
                settle(waiting, TaskStatus.STOPPED, waiting.progress(), null, BigDecimal.ZERO);
                return;
            }
        }
        if (waiting.status() == TaskStatus.NEEDS_CONFIRMATION) {
            // Stopped on a question: nothing is running to cancel, so it is settled here. Its session is released,
            // the to-do item closes, and a later reply has no task to go to.
            settle(waiting, TaskStatus.STOPPED, waiting.progress(), null, BigDecimal.ZERO);
            return;
        }
        if (waiting.status() == TaskStatus.PENDING && waiting.workspaceDir() == null) {
            synchronized (schedulerLock) { // not started yet: take it out of the queue
                Deque<QueuedRun> q = queues.get(waiting.createdBy());
                if (q != null) {
                    q.removeIf(r -> r.taskId().equals(id));
                }
            }
            Task stopped = waiting.finished(TaskStatus.STOPPED, 0, null);
            tasks.save(stopped);
            publish(stopped, null);
            return;
        }
        Cancellation cancellation = activeRuns.get(id);
        if (cancellation != null) {
            cancellation.cancel();
        }
    }

    /**
     * Takes a task that has not started back to waiting for its owner (NEEDS_CONFIRMATION); the owner's next
     * confirmation (any message) lets it start, see {@link #sendMessage}. Refused once it has started.
     */
    public void holdForConfirmation(String id, String owner) {
        Task task = require(id, owner);
        if (task.status() != TaskStatus.PENDING || task.workspaceDir() != null) {
            throw new TaskBusyException(id);
        }
        synchronized (schedulerLock) {
            Deque<QueuedRun> q = queues.get(task.createdBy());
            if (q != null) {
                q.removeIf(r -> r.taskId().equals(id));
            }
        }
        Task held = task.withStatus(TaskStatus.NEEDS_CONFIRMATION);
        tasks.save(held);
        publish(held, null);
    }

    /** Soft delete: marks the task DELETED so it drops out of the list; the row is kept. */
    public void delete(String id, String owner) {
        Task task = requireStopper(id, owner);
        children(id).forEach(k -> delete(k.id(), owner));
        Cancellation cancellation = activeRuns.get(id);
        if (cancellation != null) {
            cancellation.cancel();   // a running turn will settle to STOPPED and release its session
        }
        synchronized (schedulerLock) {
            Deque<QueuedRun> q = queues.get(task.createdBy());
            if (q != null) {
                q.removeIf(r -> r.taskId().equals(id));
            }
            TaskSessionPool.Session session = pool.sessionForTask(id);
            if (session != null && task.status() != TaskStatus.RUNNING) {
                pool.release(session);   // paused/idle binding: free it now
            }
            pool.dropReservation(id);    // a reservation it held while another task ran in the session
        }
        nextTurnImages.remove(id);
        com.superagent.plugin.api.TaskHarness harness = harnesses.get(task.flow());
        if (harness != null && task.status() != TaskStatus.RUNNING) {
            harnessState(id).ifPresent(harness::discard); // its worktree or clone; a running one is cleaned up when it stops
        }
        tasks.save(task.withStatus(TaskStatus.DELETED));
        tryDispatch(task.createdBy());
    }

    // --- resilience (TaskRecovery, driven by the watchdog) ---

    /** Overall retry budget before a task is given up for good. */
    private static final int MAX_ATTEMPTS = 5;

    @Override
    public Set<String> activeTaskIds() {
        return Set.copyOf(activeRuns.keySet());
    }

    @Override
    public void recover(String id) {
        Task task = tasks.findTask(id).orElse(null);
        if (task == null || (task.status() != TaskStatus.RUNNING && task.status() != TaskStatus.ERROR)) {
            return;
        }
        if (activeRuns.containsKey(id) || shuttingDown) {
            return; // actually executing here; healthy (or the server is going down: the next start resumes it)
        }

        TaskRunState state = runStates.find(id).orElseGet(() -> TaskRunState.initial(id, deriveSessionId(task)));
        if (state.interruptedByRestart() && task.status() == TaskStatus.RUNNING) {
            resumeAfterRestart(task, state);
            return;
        }
        if (state.attemptCount() >= MAX_ATTEMPTS) {
            if (task.status() != TaskStatus.ERROR) {
                Task failed = task.finished(TaskStatus.ERROR, task.progress(),
                        "retry budget exhausted after " + MAX_ATTEMPTS + " attempts");
                tasks.save(failed);
                publish(failed, null);
                log.warn("task {} given up after {} attempts", id, state.attemptCount());
            } // already failed for good: said once when it was given up, not on every sweep
            return;
        }

        boolean failure = task.status() == TaskStatus.ERROR;
        // A retry goes on in the task's own conversation: its context is what keeps the work cheap and coherent. Only
        // a conversation the API rejects (e.g. thinking blocks it no longer accepts) is broken for good: it fails the
        // same way every time it is resumed, so that one is left for a fresh session (same workspace).
        boolean rotate = failure && com.superagent.plugin.api.ApiErrors.isClientError(task.error());

        String sessionId;
        boolean firstTurn;
        synchronized (schedulerLock) {
            TaskSessionPool.Session bound = pool.sessionForTask(id);
            if (bound != null && !rotate) {
                pool.resumeBusy(bound);           // same-process stall: reuse the still-bound session
                sessionId = bound.id;
                firstTurn = false;
            } else if (rotate) {
                sessionId = UUID.randomUUID().toString();   // fresh conversation, same workspace (keep prior work)
                firstTurn = true;
                pool.adopt(task.createdBy(), task.agentType(), id, sessionId, task.workspaceDir(), false).model = task.model();
            } else {
                sessionId = boundSessionId(task);   // restart: pool is empty, resume the task's own agent session
                firstTurn = false;
                pool.adopt(task.createdBy(), task.agentType(), id, sessionId, task.workspaceDir(), true).model = task.model();
            }
        }

        TaskRunState next = rotate ? state.rotatedTo(sessionId)
                : failure ? state.failedOnSameSession() : state.resumed();
        runStates.save(next);

        Task running = task.withStatus(TaskStatus.RUNNING);
        tasks.save(running);
        publish(running, null);
        String sid = sessionId;
        boolean ft = firstTurn;
        log.info("recovering task {} (attempt {}, failures {}, rotate={}, session {})",
                id, next.attemptCount(), next.failureCount(), rotate, sid);
        // Still RUNNING just after a start: left by a crash (no shutdown marked it), and its Worker is reconnecting too,
        // as after a restart. A run that failed (ERROR) is retried at once: elsewhere, if its Worker is gone.
        boolean justStarted = !failure
                && java.time.Duration.between(startedAt, Instant.now()).compareTo(workerReconnect) < 0;
        executor.execute(TenantContext.wrap(() -> {
            if (justStarted) {
                awaitWorker(running);
            }
            recoverRun(running, sid, ft);
        }));
    }

    /** A run the last shutdown cut short: picked up on its own conversation, and not counted as a retry. */
    private void resumeAfterRestart(Task task, TaskRunState state) {
        boolean fresh = state.agentSessionId() == null || state.agentSessionId().isBlank(); // its first turn never ran
        String sessionId = fresh ? UUID.randomUUID().toString() : state.agentSessionId();
        synchronized (schedulerLock) {
            TaskSessionPool.Session bound = pool.sessionForTask(task.id());
            if (bound != null && !fresh) {
                pool.resumeBusy(bound);
                sessionId = bound.id;
            } else {
                pool.adopt(task.createdBy(), task.agentType(), task.id(), sessionId, task.workspaceDir(), !fresh).model = task.model();
            }
        }
        runStates.save(fresh ? new TaskRunState(task.id(), sessionId, state.failureCount(), state.attemptCount(), Instant.now())
                : state.resumedAfterRestart());
        runStore.appendEvent(AgentEvent.of(task.id(), Long.MAX_VALUE, AgentEventType.SYSTEM, "服务已重启，从中断处继续。"));
        String sid = sessionId;
        log.info("resuming task {} interrupted by the restart (session {}, attempt {} — not counted)",
                task.id(), sid, state.attemptCount());
        executor.execute(TenantContext.wrap(() -> {
            awaitWorker(task);
            recoverRun(task, sid, fresh);
        }));
    }

    /** How long a Worker has to reconnect after the control plane restarts (v0.4 §11). */
    static final java.time.Duration WORKER_RECONNECT = java.time.Duration.ofMinutes(5);

    /**
     * A restart drops every Worker's connection: the task's own Worker (its workspace and session are there) is waited
     * for, up to {@link #WORKER_RECONNECT}, rather than its run failing in the moment before it reconnects. One that
     * doesn't come back is a lost Worker: the run fails and is retried as any failed run is.
     */
    private void awaitWorker(Task task) {
        if (placement == null || task.workspaceDir() == null || com.superagent.core.workspace.WorkspaceRef.of(task.workspaceDir()).isLocal()) {
            return;
        }
        long deadline = System.nanoTime() + workerReconnect.toNanos();
        if (!placement.usable(task.workspaceDir())) {
            log.info("task {}: waiting for its Worker to reconnect before resuming", task.id());
        }
        while (!placement.usable(task.workspaceDir()) && System.nanoTime() < deadline) {
            try {
                Thread.sleep(250);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    private java.time.Duration workerReconnect = WORKER_RECONNECT;
    private final Instant startedAt = Instant.now();

    /** Tests: a shorter wait for the task's Worker after a restart. */
    void setWorkerReconnect(java.time.Duration wait) {
        this.workerReconnect = wait;
    }

    /** The pool session id equals the workspace dir's name (see TaskSessionPool), so it is recoverable without extra state. */
    private String deriveSessionId(Task task) {
        if (task.workspaceDir() == null || task.workspaceDir().isBlank()) {
            return UUID.randomUUID().toString();
        }
        // The dir may sit on a Worker (worker:<id>:/path): take the name of its root there, not of the whole reference.
        return Path.of(com.superagent.core.workspace.WorkspaceRef.of(task.workspaceDir()).root()).getFileName().toString();
    }

    /**
     * Picks up an interrupted run where it stopped. A fresh session sees none of the earlier conversation, so it is
     * given the task again (and a coding task its PRD and the step it is on), never just "carry on".
     */
    private void recoverRun(Task task, String sessionId, boolean freshSession) {
        com.superagent.plugin.api.TaskHarness harness = harnessFor(task);
        if (harness != null) {
            try {
                harnessState(task.id()).ifPresent(st -> harness.afterRestart(task, st, harnessHost));
            } catch (RuntimeException e) {
                log.warn("task {}: afterRestart failed", task.id(), e);
                harnessHost.note(task, "重启后的检查出错：" + com.superagent.plugin.api.Failures.describe(e));
            }
            run(task, task.brief(), sessionId, freshSession, true); // the harness picks up at the step it stopped on
            return;
        }
        if (!freshSession) {
            run(task, RESUME_NOTE, sessionId, false, false);
        } else if (splits(task)) {
            run(task, FRESH_NOTE + "\n\n任务说明：\n" + task.brief(), sessionId, true, false); // don't plan the subtasks again
        } else {
            run(task, FRESH_NOTE + "\n\n" + task.brief(), sessionId, true, true);
        }
    }

    static final String NEW_TASK_NOTE = "（以下是一个新任务，和这个会话里之前的任务无关。之前的对话只作背景参考，"
            + "以下面的任务说明为准，不要去完成或验收之前的任务。）";
    private static final String RESUME_NOTE =
            "服务刚恢复，或上一次执行被中断。请检查工作区已有成果，从中断处继续完成本任务；若其实已完成，请做收尾并给出交付总结。";
    static final String MOVED_NOTE = "（执行这个任务的机器已经不在了，现在换了一台、开了新会话，看不到之前的对话，之前的工作区也拿不到了。"
            + "已经交付的文件在「文件」里（file_list 能找到），交过的笔记平台还留着：先看看哪些已经做完，不要重做，接着把任务做完。）";

    /**
     * v0.4 §3, §5: a task whose Worker can't take runs (gone, revoked, draining) carries on in a new workspace on one
     * that can, in a new conversation; the task is saved with its new workspace. One whose flow keeps a directory of
     * its own (a coding task's checkout) stays: its code is there; so does one whose workspace was left on this server
     * from before the Workers (it ends, saying to start it again). Returns the task as it now is.
     */
    private Task elsewhereIfItsWorkerIsGone(Task task) {
        if (placement == null || task.workspaceDir() == null || pool.usable(task.workspaceDir())
                || com.superagent.core.workspace.WorkspaceRef.of(task.workspaceDir()).isLocal() // left on this server: ends, as before
                || harnessState(task.id()).map(s -> s.dir != null).orElse(false)) {
            return task;
        }
        TaskSessionPool.Session s;
        try {
            synchronized (schedulerLock) {
                s = pool.moveElsewhere(task.createdBy(), task.agentType(), task.id());
            }
        } catch (com.superagent.core.error.BusyException e) {
            return task; // no Worker can take it now either: the run fails and is retried like any other
        }
        s.model = task.model();
        Task moved = task.withWorkspaceDir(s.workspaceDir);
        tasks.save(moved);
        runStore.appendEvent(AgentEvent.of(task.id(), Long.MAX_VALUE, AgentEventType.SYSTEM,
                "原来的执行机器不在了：换到另一台、开新会话接着做（交付过的文件和笔记都还在）。"));
        log.info("task {} moves to {}: its machine can't take runs", task.id(), s.workspaceDir);
        return moved;
    }

    /**
     * Its workspace is on a Worker that can't take runs now (gone, revoked, draining): a run that failed there failed
     * for the machine, not the model, so a stronger model wouldn't help; the retry moves it ({@link #run}).
     */
    private boolean itsMachineIsGone(Task task) {
        String ws = task.workspaceDir();
        return placement != null && ws != null && !com.superagent.core.workspace.WorkspaceRef.of(ws).isLocal()
                && !pool.usable(ws);
    }

    static final String FRESH_NOTE =
            "（上一次执行中断了，这是一个新会话，看不到之前的对话。工作区里可能已有这个任务的部分成果：先检查，已完成的不要重做，接着把任务做完。）";

    /** Dispatches a scheduled turn: coding tasks run the fixed PRD→develop→verify flow, others run single-pass. */
    private void run(Task task, String prompt, String agentSessionId, boolean sessionFirstTurn, boolean wrapBriefPrompt) {
        if (pluginOff(task)) {
            settle(task, TaskStatus.STOPPED, task.progress(), "管理员已停用这个任务类型的插件，任务不再继续。", BigDecimal.ZERO);
            return;
        }
        if (shuttingDown) {
            // Started as the server went down: the next start runs it. A first turn never opened its conversation.
            if (sessionFirstTurn) {
                markInterruptedBeforeItsConversation(task.id());
            } else {
                markInterrupted(task.id());
            }
            return;
        }
        Task moved = elsewhereIfItsWorkerIsGone(task);
        if (moved == task) {
            runHere(task, prompt, agentSessionId, sessionFirstTurn, wrapBriefPrompt);
        } else if (harnessFor(moved) != null) {
            // A flow gives the step it is on itself; a reply the user just sent still goes to it.
            runHere(moved, prompt, pool.sessionForTask(moved.id()).id, true, wrapBriefPrompt);
        } else {
            // A new conversation on another Worker sees nothing of before: it's given the task again.
            String latest = wrapBriefPrompt || RESUME_NOTE.equals(prompt) ? "" : "\n\n用户最新的消息：\n" + prompt;
            runHere(moved, MOVED_NOTE + "\n\n" + (splits(moved) ? "任务说明：\n" : "") + moved.brief() + latest,
                    pool.sessionForTask(moved.id()).id, true, !splits(moved) && wrapBriefPrompt); // a complex task doesn't plan again
        }
    }

    private void runHere(Task task, String prompt, String agentSessionId, boolean sessionFirstTurn, boolean wrapBriefPrompt) {
        Cancellation cancellation = new Cancellation();
        activeRuns.put(task.id(), cancellation);
        TenantContext.current().ifPresent(c -> activeCompanies.put(task.id(), c));
        try {
            com.superagent.plugin.api.TaskHarness harness = harnessFor(task);
            if (harness != null) {
                // wrapBrief=true is a first or recovered run; false carries the user's reply to the step it waits on.
                driveHarness(task, harness, wrapBriefPrompt ? null : prompt, agentSessionId, sessionFirstTurn, cancellation);
            } else {
                runTurn(task, prompt, agentSessionId, sessionFirstTurn, wrapBriefPrompt, cancellation);
            }
        } finally {
            if (activeRuns.remove(task.id(), cancellation)) {
                activeCompanies.remove(task.id());
            }
            synchronized (activeRuns) {
                activeRuns.notifyAll();
            }
        }
    }

    // --- shutdown ---

    /** The server is going down: no new run starts here, and the watchdog leaves tasks alone. */
    void beginShutdown() {
        shuttingDown = true;
    }

    /** Waits up to {@code timeout} for the running turns to end on their own; true when none is left. */
    boolean awaitIdle(java.time.Duration timeout) throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        synchronized (activeRuns) {
            while (!activeRuns.isEmpty()) {
                long left = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
                if (left <= 0) {
                    return false;
                }
                activeRuns.wait(Math.min(left, 200));
            }
        }
        return true;
    }

    /**
     * Cuts short every run still going: each is marked as interrupted by the restart (so the next start resumes it
     * at once, without spending its retry budget) and noted in its run log; then {@code endProcesses} runs (before
     * the turns are cancelled, which would kill only the CLI and orphan its children) and the turns are stopped.
     */
    Set<String> interruptRemaining(Runnable endProcesses) {
        Set<String> ids = Set.copyOf(activeRuns.keySet());
        for (String id : ids) {
            String company = activeCompanies.get(id);
            Runnable mark = () -> {
                markInterrupted(id);
                runStore.appendEvent(AgentEvent.of(id, Long.MAX_VALUE, AgentEventType.SYSTEM,
                        "服务重启，这一轮执行被中断；服务启动后会从中断处自动继续（不计入重试次数）。"));
            };
            if (company != null) {
                TenantContext.run(company, mark);
            } else {
                mark.run();
            }
        }
        endProcesses.run();
        for (String id : ids) {
            Cancellation c = activeRuns.get(id);
            if (c != null) {
                c.cancel();
            }
        }
        if (!ids.isEmpty()) {
            log.warn("shutdown: interrupted {} running task(s): {}", ids.size(), ids);
        }
        return ids;
    }

    /** No conversation to resume: the restart starts one (an interrupted state without a session says so). */
    private void markInterruptedBeforeItsConversation(String id) {
        interruptedByShutdown.add(id);
        TaskRunState state = runStates.find(id).orElseGet(() -> TaskRunState.initial(id, null));
        runStates.save(new TaskRunState(id, null, state.failureCount(), state.attemptCount(), Instant.now(), true));
    }

    private void markInterrupted(String id) {
        interruptedByShutdown.add(id);
        TaskRunState state = runStates.find(id).orElseGet(() -> tasks.findTask(id)
                .map(t -> TaskRunState.initial(id, boundSessionId(t))).orElse(null));
        if (state != null) {
            runStates.save(state.interruptedByRestart(null));
        }
    }

    private record TurnResult(String finalText, BigDecimal cost, boolean cancelled, boolean hitBudget, boolean permissionDenied,
                              long contextTokens) {
        TurnResult(String finalText, BigDecimal cost, boolean cancelled, boolean hitBudget, boolean permissionDenied) {
            this(finalText, cost, cancelled, hitBudget, permissionDenied, 0);
        }
        TurnResult(String finalText, BigDecimal cost, boolean cancelled, boolean hitBudget) {
            this(finalText, cost, cancelled, hitBudget, false);
        }
        TurnResult(String finalText, BigDecimal cost, boolean cancelled) {
            this(finalText, cost, cancelled, false);
        }

        boolean needsConfirmation() {
            // Only a real blocking question counts: a line that STARTS with the marker (per the wrapped
            // brief's instruction). A passing mention in a summary must not falsely pause a finished task.
            return finalText != null
                    && finalText.lines().anyMatch(line -> line.stripLeading().startsWith(CONFIRM_MARKER));
        }
    }

    /** Runs one agent turn, persisting its events/messages; returns the outcome without settling. */
    private TurnResult executeTurn(Task task, String prompt, String agentSessionId, boolean sessionFirstTurn,
                                   boolean wrapBriefPrompt, Runnable onToolUse, Cancellation cancellation) {
        return executeTurn(task, prompt, agentSessionId, sessionFirstTurn, wrapBriefPrompt, onToolUse, cancellation, null);
    }

    /** {@code label}: what the turn is, for its timing (a coding phase's key), or null. */
    private TurnResult executeTurn(Task task, String prompt, String agentSessionId, boolean sessionFirstTurn,
                                   boolean wrapBriefPrompt, Runnable onToolUse, Cancellation cancellation, String label) {
        return executeTurn(task, prompt, agentSessionId, sessionFirstTurn, wrapBriefPrompt, onToolUse, cancellation, label,
                false, false);
    }

    /**
     * {@code readOnly}: read-only tools, no file, MCP or connector tools. {@code independentCheck}: a turn that judges
     * the work (review, acceptance, checks): it runs without the doer's identity and memory, so it doesn't speak for the doer.
     * {@code maxTools}: the turn is cut after this many tool calls (0: no limit); {@code hitBudget} says it was.
     */
    private TurnResult executeTurn(Task task, String prompt, String agentSessionId, boolean sessionFirstTurn,
                                   boolean wrapBriefPrompt, Runnable onToolUse, Cancellation cancellation, String label,
                                   boolean readOnly, boolean independentCheck) {
        return executeTurn(task, prompt, agentSessionId, sessionFirstTurn, wrapBriefPrompt, onToolUse, cancellation,
                label, readOnly, independentCheck, 0);
    }

    /** As above, with the tool-call budget a judging turn may run to. */
    private TurnResult executeTurn(Task task, String prompt, String agentSessionId, boolean sessionFirstTurn,
                                   boolean wrapBriefPrompt, Runnable onToolUse, Cancellation cancellation, String label,
                                   boolean readOnly, boolean independentCheck, int maxTools) {
        if (placement != null && task.workspaceDir() != null
                && com.superagent.core.workspace.WorkspaceRef.of(task.workspaceDir()).isLocal()) {
            throw new WorkspaceLeftBehind(task.workspaceDir());
        }
        com.superagent.core.timing.TurnTimer timer = new com.superagent.core.timing.TurnTimer();
        // The same turn still running on its Worker since before a restart: taken back, under its own message.
        com.superagent.core.task.TaskTurnRun prior = takeBack(task, label, agentSessionId);
        String turnId = prior != null ? prior.messageId() : UUID.randomUUID().toString();
        try {
            return timedTurn(task, prompt, agentSessionId, sessionFirstTurn, wrapBriefPrompt, onToolUse, cancellation,
                    timer, turnId, readOnly, label, independentCheck, maxTools, prior);
        } finally {
            try {
                com.superagent.core.timing.TurnTiming timing = timer.finish(task.id(), turnId, label);
                if (timings != null) {
                    try {
                        timings.save(timing);
                    } catch (RuntimeException e) {
                        log.warn("could not keep the timing of a turn of task {}: {}", task.id(), e.getMessage());
                    }
                }
                recordTurn(task, timing, label);
            } catch (RuntimeException e) {
                log.warn("could not keep the timing of a turn of task {}: {}", task.id(), e.getMessage());
            }
        }
    }

    /** One model span per turn, plus one tool span per tool the turn used; both attach to the task's trace. */
    private void recordQuality(String taskId, com.superagent.core.observability.QualityType type, double value,
                               String source) {
        if (observability == null || taskId == null) {
            return;
        }
        observability.quality(new com.superagent.core.observability.QualitySignal(UUID.randomUUID().toString(),
                "task:" + taskId, taskId, type, value, source == null ? "SYSTEM" : source, 1.0, Instant.now()));
    }

    private void recordTurn(Task task, com.superagent.core.timing.TurnTiming timing, String label) {
        if (observability == null || timing.startedAt() == null || timing.finishedAt() == null) {
            return;
        }
        String traceId = "task:" + task.id();
        java.util.Map<String, Object> experiment = experimentAttributes(task.id());
        com.superagent.core.observability.TurnSpans.record(observability, traceId, timing, task.model(), label,
                experiment, com.superagent.core.observability.ObsStatus.OK);
        if (task.workspaceDir() != null) {
            try {
                com.superagent.core.workspace.WorkspaceRef ref =
                        com.superagent.core.workspace.WorkspaceRef.of(task.workspaceDir());
                if (ref != null && !ref.isLocal()) {
                    java.util.Map<String, Object> workerAttributes = new java.util.LinkedHashMap<>();
                    workerAttributes.put("worker.id", ref.worker());
                    workerAttributes.put("worker.workspace", ref.root());
                    String isolation = placement == null ? null : placement.isolationFor(ref.worker());
                    if (isolation != null) {
                        workerAttributes.put("worker.isolation", isolation);
                    }
                    workerAttributes.putAll(experiment);
                    observability.startSpan(new com.superagent.core.observability.ObsSpan(
                            UUID.randomUUID().toString(), traceId, null,
                            com.superagent.core.observability.ObsKind.WORKER, "worker", label, 1,
                            timing.startedAt(), timing.finishedAt(),
                            com.superagent.core.observability.ObsStatus.OK, null, null, null, null, null, null, null,
                            null, workerAttributes, 1));
                }
            } catch (RuntimeException e) {
                log.warn("could not record the Worker span of task {}: {}", task.id(), e.getMessage());
            }
        }
    }

    private java.util.Map<String, Object> experimentAttributes(String taskId) {
        if (experimentStore == null) {
            return java.util.Map.of();
        }
        try {
            return experimentStore.assignment(taskId).map(a -> {
                java.util.Map<String, Object> out = new java.util.LinkedHashMap<>();
                out.put("experiment", a.key());
                out.put("variant", a.variant());
                out.put("experiment.model", a.model());
                return out;
            }).orElse(java.util.Map.of());
        } catch (RuntimeException e) {
            log.warn("could not read experiment assignment for task {}: {}", taskId, e.getMessage());
            return java.util.Map.of();
        }
    }

    private TurnResult timedTurn(Task task, String prompt, String agentSessionId, boolean sessionFirstTurn,
                                 boolean wrapBriefPrompt, Runnable onToolUse, Cancellation cancellation,
                                 com.superagent.core.timing.TurnTimer timer, String messageId, boolean readOnly,
                                 String step, boolean independentCheck, int maxTools,
                                 com.superagent.core.task.TaskTurnRun prior) {
        AgentRunner runner = runners.get(task.agentType());
        if (runner == null) {
            throw new IllegalStateException("No runner for agent type " + task.agentType());
        }
        StringBuilder text = new StringBuilder();
        AtomicReference<String> result = new AtomicReference<>();
        AtomicReference<BigDecimal> turnCost = new AtomicReference<>(BigDecimal.ZERO);
        AtomicReference<String> error = new AtomicReference<>();

        // The task's spend: our estimate from its tokens, for every CLI; what the CLI says only where we have no price.
        AtomicReference<BigDecimal> estimated = new AtomicReference<>();
        String cli = task.agentType().cliName();
        // On an employee's own computer: their own sign-in, and their usage (v0.4 §7): no company Key is looked for, the
        // company needn't have one for that CLI at all.
        java.util.Optional<String> computerOf = personalRuns == null ? java.util.Optional.empty()
                : personalRuns.ownerOf(task.workspaceDir());
        // There, a task with no model runs the CLI's own default (as created, see create): no company default stands
        // in, and the company's task-model list (which may be empty) has nothing to say about it.
        boolean ownDefault = computerOf.isPresent() && task.model() == null;
        String model = ownDefault ? null : effectiveModel(task);
        if (!ownDefault && selector != null && selector.taskModels() != null) {
            var offered = selector.taskModels();
            if (model == null || offered.stream().noneMatch(m -> taskModelMatches(m, model, cli))) {
                throw new IllegalArgumentException("任务模型 " + (model == null ? "未指定" : model)
                        + " 不在已启用、可运行且允许任务使用的模型列表中，请在 Supported models 配置后重试。");
            }
        }
        String notHere = computerOf.isPresent() ? com.superagent.worker.hub.PersonalRuns.refusal(runner) : null;
        if (notHere != null) {
            throw new IllegalArgumentException(notHere);
        }
        CredentialService.Choice choice = credentials == null || computerOf.isPresent() ? new CredentialService.Choice(null)
                : credentials.current(cli, model);
        boolean managed = computerOf.isEmpty() && managedRuns != null && managedRuns.serves(cli);
        // #34: turnId = task.id(); payer = task creator. Managed path injects a run token, never the company Key.
        // Open before UsageContext so CLI TOKENS share the managed runId with gateway settlements.
        String taskAgentId = taskAgents == null ? null : taskAgents.agentOf(task.id()).orElse(null);
        com.superagent.core.gateway.ManagedRun managedRun = null;
        com.superagent.core.chat.RunCredential runCredential = choice.credential();
        if (managed) {
            managedRun = managedRuns.open(cli, task.id(), task.createdBy(), model,
                    com.superagent.core.gateway.RunAttribution.of(taskAgentId, task.id(), null, messageId, step));
            runCredential = managedRun.credential();
        }
        if (cliKeyPolicy != null) {
            cliKeyPolicy.check(cli, runCredential);
        }
        String managedRunId = managedRun != null ? managedRun.credential().id() : null;
        com.superagent.core.usage.UsageContext forCompany = new com.superagent.core.usage.UsageContext(task.createdBy(),
                com.superagent.core.usage.UsageContext.SOURCE_TASK, taskAgentId, task.id(), null, cli,
                messageId, step, managedRunId);
        com.superagent.core.usage.UsageContext paying = computerOf.isPresent() ? forCompany.onLocalAccount() : forCompany;
        if (computerOf.isPresent()) {
            runStore.appendEvent(AgentEvent.of(task.id(), Long.MAX_VALUE, AgentEventType.SYSTEM,
                    personalRuns.note(computerOf.get())));
        }
        com.superagent.core.usage.RunMeter meter = new com.superagent.core.usage.RunMeter(cancellation);
        // A judging turn (a review) gets a budget of tool calls: past it the turn is ended on its own, and the harness
        // asks the model for its conclusion in the same conversation. The person's own stop goes through the parent.
        // The child is also how the platform ends a turn whose tools keep hitting a write denial: a model that cannot
        // write usually goes on probing the environment for many minutes.
        Cancellation turnScope = cancellation.child();
        AtomicInteger toolCalls = new AtomicInteger();
        java.util.concurrent.atomic.AtomicLong contextSeen = new java.util.concurrent.atomic.AtomicLong();
        java.util.concurrent.atomic.AtomicBoolean permissionDenied = new java.util.concurrent.atomic.AtomicBoolean();
        java.util.concurrent.atomic.AtomicBoolean permissionStopped = new java.util.concurrent.atomic.AtomicBoolean();
        AtomicInteger permissionDenials = new AtomicInteger();
        java.util.concurrent.atomic.AtomicBoolean readOnlyBreach = new java.util.concurrent.atomic.AtomicBoolean();
        java.util.concurrent.atomic.AtomicBoolean usageReported = new java.util.concurrent.atomic.AtomicBoolean();
        java.util.concurrent.atomic.AtomicBoolean modelResponded = new java.util.concurrent.atomic.AtomicBoolean();
        // Whatever the run prints is shown and kept for everyone on the task: mask secrets first.
        com.superagent.core.security.SecretRedactor redactor = new com.superagent.core.security.SecretRedactor();
        // Taken back: its output comes again from the start; what was kept before the restart isn't kept twice.
        long seen = prior == null ? -1 : lastSeq(task.id(), messageId);
        // The model streams text in token-sized pieces. The run log needs blocks, not each piece: buffer them and
        // write one row per block (when something else happens, every ~0.75s, or at 4k characters). Thinking is not
        // kept at all — it costs the most to store and adds little to reading back what the task did.
        StringBuilder textBuf = new StringBuilder();
        long[] textFlushAt = {0};
        // A block is kept under its last piece's number: a turn taken back after a restart skips what is kept by number,
        // so the pieces a kept block already holds aren't written again.
        long[] textSeq = {0};
        java.time.Instant[] textAt = {null};
        Runnable flushText = () -> {
            if (textBuf.isEmpty()) {
                return;
            }
            runStore.appendEvent(new AgentEvent(task.id(), messageId, textSeq[0], AgentEventType.TEXT,
                    textBuf.toString(), textAt[0] == null ? java.time.Instant.now() : textAt[0]));
            textBuf.setLength(0);
            textFlushAt[0] = System.currentTimeMillis();
            textAt[0] = null;
        };
        AgentEventSink sink = timer.tapTools(redactor.wrap(event -> {
            if (detached.contains(task.id()) || (event.seq() <= seen && event.seq() != Long.MAX_VALUE)) {
                return; // let go at shutdown (it runs on, to be taken back), or said before the restart
            }
            if (event.type() == AgentEventType.TOKENS) {
                java.util.List<com.superagent.core.usage.TokenUsage> used;
                try {
                    used = com.superagent.runtime.cli.Tokens.parse(event.payload());
                } catch (RuntimeException e) {
                    // Unreadable: the turn's tokens are lost either way, so leave it to recordMissing to keep a
                    // usage_missing row — otherwise the spend vanishes with no trace.
                    log.warn("task {}: unreadable token usage, no row kept: {}", task.id(), e.getMessage());
                    return;
                }
                usageReported.set(true);
                for (com.superagent.core.usage.TokenUsage u : used) {
                    contextSeen.accumulateAndGet(u.contextTokens(), Math::max);
                }
                Double usd = usage == null ? null : usage.record(paying, event.payload(), meter.stats());
                if (usd != null) {
                    estimated.accumulateAndGet(BigDecimal.valueOf(usd), (a, b) -> a == null ? b : a.add(b));
                }
                return;
            }
            if (event.type() == AgentEventType.USAGE) {
                try { turnCost.set(new BigDecimal(event.payload())); } catch (RuntimeException ignore) { /* keep 0 */ }
                return; // cost metadata, not part of the visible output stream
            }
            if ((event.type() == AgentEventType.TOOL_RESULT || event.type() == AgentEventType.ERROR)
                    && permissionFailure(event.payload())) {
                if (!permissionDenied.getAndSet(true)) {
                    log.warn("task {}: the CLI reported a permission denial ({} event) in {}", task.id(), event.type(),
                            task.workspaceDir());
                }
                if (permissionDenials.incrementAndGet() >= PERMISSION_DENIAL_STOP
                        && permissionStopped.compareAndSet(false, true)) {
                    // Twice is not an accident: end the turn now instead of letting the model investigate the machine.
                    log.warn("task {}: ending the turn after {} permission denials", task.id(), permissionDenials.get());
                    turnScope.cancel();
                }
            }
            meter.see(event);
            if (event.type() == AgentEventType.TEXT || event.type() == AgentEventType.THINKING
                    || event.type() == AgentEventType.RESULT || event.type() == AgentEventType.TOOL_USE) {
                modelResponded.set(true);
            }
            if (event.type() == AgentEventType.THINKING) {
                return; // not kept: the run log says what was done, not what was considered
            }
            if (event.type() == AgentEventType.TEXT) {
                textSeq[0] = event.seq();
                if (textBuf.isEmpty()) {
                    textAt[0] = event.createdAt();
                    textFlushAt[0] = System.currentTimeMillis(); // the clock starts with the block, not at 0
                }
                textBuf.append(event.payload() == null ? "" : event.payload());
                text.append(event.payload() == null ? "" : event.payload());
                if (textBuf.length() >= 4096 || System.currentTimeMillis() - textFlushAt[0] >= 750) {
                    flushText.run();
                }
                return;
            }
            flushText.run(); // a block of text ends where another kind of event starts
            // Platform notes (a step starting, a check passing) arrive with no number of their own; give them one,
            // or the page's incremental read could never move past them.
            long seq = event.seq() == Long.MAX_VALUE ? runStore.nextSeq(task.id()) : event.seq();
            runStore.appendEvent(new AgentEvent(task.id(), messageId, seq,
                    event.type(), forStorage(event.type(), event.payload()), event.createdAt()));
            switch (event.type()) {
                case RESULT -> result.set(event.payload());
                case TOOL_USE -> {
                    if (onToolUse != null) onToolUse.run();
                    if (readOnly && writesFiles(event.payload()) && readOnlyBreach.compareAndSet(false, true)) {
                        // The CLI let a read-only turn edit files (its own allowlist or modes let it through): end it.
                        log.warn("task {}: a read-only {} turn called {}; ending it", task.id(), step, event.payload());
                        runStore.appendEvent(AgentEvent.of(task.id(), Long.MAX_VALUE, AgentEventType.SYSTEM,
                                "只读步骤里调用了改文件的工具（" + firstWord(event.payload()) + "），平台已中止这一轮"));
                        turnScope.cancel();
                    }
                    // Past the budget the turn is ended: the harness gets what it said so far and asks it to conclude.
                    if (maxTools > 0 && toolCalls.incrementAndGet() > maxTools) {
                        turnScope.cancel();
                    }
                }
                case ERROR -> error.set(event.payload());
                default -> { /* system / tool_result already persisted */ }
            }
        }));

        // A silent CLI (a slow model, a long command, a network gap) is said in the run log, and never interrupted.
        StalledTurn stalled = new StalledTurn(sink, task.id(), messageId);
        AgentEventSink watched = stalled::emit;

        // agentSessionId is the pool session's id: --session-id on its first turn, --resume after,
        // so a reused session keeps its accumulated context. Events are re-keyed to task.id above.
        // A per-turn token gives this run the file and skill tools for its owner only, revoked after the turn.
        McpGrants.Grant grant = readOnly || mcpGrants == null || task.workspaceDir() == null ? null
                : mcpGrants.openTask(task.createdBy(), task.id(), task.workspaceDir());
        // The company's connectors, with the identity of whoever created the task (their own authorizations).
        List<McpServerSpec> connected = readOnly || connectors == null ? List.of() : connectors.mcpServersFor(task.createdBy());
        List<String> tools = readOnly ? READ_ONLY_TOOLS : allowedTools;
        if (grant != null || !connected.isEmpty()) {
            tools = new ArrayList<>(allowedTools);
            if (grant != null) {
                tools.addAll(McpGrants.WORK_TOOLS);
                if (toolCatalog != null) {
                    for (String name : toolCatalog.toolNames(grant)) {
                        if (!tools.contains(name)) {
                            tools.add(name);
                        }
                    }
                }
                tools.addAll(TaskNoteMcpTools.ALLOWED);
                com.superagent.plugin.api.TaskHarness kind = task.flow() == null ? null : harnesses.get(task.flow());
                if (kind != null) {
                    tools.addAll(kind.taskTools());
                }
            }
            tools.addAll(com.superagent.platform.connector.ConnectorService.toolPatterns(connected));
        }
        if (grant != null && splits(task)) {
            tools = new ArrayList<>(tools);
            tools.addAll(SubtaskMcpTools.ALLOWED);
        }
        redactor.add(choice.credential());
        AgentRunRequest request = new AgentRunRequest(
                agentSessionId, sessionFirstTurn ? null : agentSessionId, task.workspaceDir(),
                !wrapBriefPrompt ? prompt
                        // a reused conversation holds the tasks before it: say where this one starts (coding: runCoding)
                        : sessionFirstTurn ? wrapBrief(task, prompt) : NEW_TASK_NOTE + "\n\n" + wrapBrief(task, prompt),
                model,
                tools, skipPermissions && !readOnly, mcpGrants == null ? null : mcpGrants.withConnectorProxies(
                        grant == null ? null : mcpGrants.mcpConfig(grant), grant,
                        connectors == null ? List.of() : connectors.proxyTargets(task.createdBy())),
                taskSystemPrompt(task, grant != null, independentCheck),
                nextTurnImages.remove(task.id()), null, runCredential)
                // A judging turn reports on what is there; past a few thousand thinking tokens the answer isn't better,
                // only dearer and slower (a review of a 161-line change once spent 67k output tokens).
                .withThinkingTokens(independentCheck ? REVIEW_THINKING_TOKENS : null);
        String company = com.superagent.core.tenant.TenantContext.current().orElse(null);
        if (company != null) {
            // Security domain: company + delegate + authorization scope (this task's step run).
            request = request.withEgressDomain(company + "/" + task.createdBy() + "/task:" + task.id());
        }
        // On a Worker its process runs under a key kept with the turn, so a restart can take it back (v0.4 §11).
        String worker = turnRuns == null ? null : workerOf(task);
        String runKey = worker == null ? null : prior != null ? prior.runKey() : freshRunKey(messageId) + ".1";
        if (prior != null) {
            if (grant != null) {
                mcpGrants.standInAdopted(prior.mcpTokenHash(), grant.token());
            }
            if (managedRun != null) {
                managedRuns.standIn(prior.gatewayTokenHash(), managedRun, worker);
            }
            runStore.appendEvent(AgentEvent.of(task.id(), Long.MAX_VALUE, AgentEventType.SYSTEM,
                    "服务重启后接回了执行机器上还在跑的这一轮。"));
        }
        String mcpHash = grant == null ? null : com.superagent.core.process.RunAdoption.hash(grant.token());
        String gatewayHash = managedRun == null ? null : com.superagent.core.process.RunAdoption.hash(managedRun.revokeToken());
        try (var retryKeys = com.superagent.runtime.process.Processes.onRetryKey(
                key -> keepTurn(task, messageId, key, worker, step, agentSessionId, mcpHash, gatewayHash))) {
            keepTurn(task, messageId, runKey, worker, step, agentSessionId, mcpHash, gatewayHash);
            timer.attemptStarted();
            try {
                runner.run(onTheirAccount(request.withRunKey(runKey)), watched, turnScope);
            } finally {
                timer.attemptEnded();
            }
            // The endpoint or key failed before the agent produced anything: switch keys and run the turn again.
            // Managed runs rotate Keys inside the gateway — do not put the next company Key into the CLI.
            boolean nothingSaid = text.isEmpty() && result.get() == null;
            if (!managed && computerOf.isEmpty() && credentials != null && nothingSaid && error.get() != null
                    && !cancellation.isCancelled() && !permissionStopped.get() && !detached.contains(task.id())) {
                java.util.Optional<CredentialService.Choice> next = credentials.failover(cli, model, choice, error.get());
                if (next.isPresent()) {
                    redactor.add(next.get().credential());
                    log.info("task {}: retrying the turn on endpoint {}", task.id(), next.get().id());
                    error.set(null);
                    String again = runKey == null ? null : runKey.replaceAll("\\.\\d+$", "") + ".2";
                    keepTurn(task, messageId, again, worker, step, agentSessionId, mcpHash, gatewayHash);
                    timer.attemptStarted();
                    try {
                        runner.run(onTheirAccount(request.withCredential(next.get().credential()).withRunKey(again)),
                                watched, turnScope);
                    } finally {
                        timer.attemptEnded();
                    }
                }
            }
        } finally {
            flushText.run(); // a turn ending on a block of text still writes it
            stalled.close();
            onWorkers.remove(task.id());
            if (runKey != null && !detached.contains(task.id())) {
                turnRuns.delete(task.id()); // over: nothing to take back (a turn let go at shutdown is kept)
            }
            if (prior != null && grant != null) {
                mcpGrants.releaseAdopted(prior.mcpTokenHash());
            }
            if (managedRun != null) {
                managedRun.close(modelRunLeases);
            }
            if (grant != null) {
                mcpGrants.close(grant);
            }
        }
        if (detached.contains(task.id())) {
            return new TurnResult("", BigDecimal.ZERO, true, false); // runs on on its Worker; the next start takes it back
        }

        if (usage != null && modelResponded.get() && !usageReported.get()) {
            usage.recordMissing(paying, model, meter.stats());
        }

        // The turn was cut at its tool-call budget (not by the person): what it said so far is still kept.
        boolean permissionStop = permissionStopped.get();
        boolean hitBudget = turnScope.cancelledOnItsOwn() && !permissionStop;
        // A RESULT with no text (the CLI sometimes streams the answer and leaves the result empty) must not
        // throw away what was said: the streamed text is the answer then.
        String finalText = result.get() != null && !result.get().isBlank() ? result.get() : text.toString();
        if (!cancellation.isCancelled() && !hitBudget && !permissionStop && error.get() != null && finalText.isBlank()) {
            // The agent itself failed (couldn't start, couldn't resume, crashed) and produced nothing.
            // Fail the task with the real reason instead of letting a gate read the empty output as
            // "needs confirmation" — a reply can't fix an agent failure; ERROR lets the watchdog retry.
            throw new IllegalStateException("Agent run failed: " + (error.get().isBlank() ? "no output" : error.get()));
        }
        runStore.appendMessage(new ChatMessage(messageId, task.id(),
                MessageRole.ASSISTANT, finalText, Instant.now()));
        if (finalText != null && !finalText.isBlank()) {
            lastReply.put(task.id(), finalText);
        }
        // On an employee's computer, on its CLI's own sign-in, the turn costs what its tokens are priced at when the
        // company pays for that account (its setting, on by default), else nothing: never what the CLI says it cost
        // (a plan's own figure), which the company's books don't take.
        boolean ownSignIn = personalRuns != null && personalRuns.ownerOf(task.workspaceDir()).isPresent();
        BigDecimal cost = estimated.get() != null ? estimated.get() : ownSignIn ? BigDecimal.ZERO : turnCost.get();
        return new TurnResult(finalText, cost, cancellation.isCancelled(), hitBudget, permissionDenied.get(),
                contextSeen.get());
    }

    /** Single-pass execution for non-coding tasks: run the turn, then settle to a terminal/confirmation status. */
    /** One steering turn on a finished task; the agent's reply lands in the run log, the delivery doc is kept. */
    private void runFollowUp(Task task, String prompt, String agentSessionId, boolean sessionFirstTurn,
                             Cancellation cancellation) {
        TurnResult turn;
        try {
            turn = executeTurn(task, prompt, agentSessionId, sessionFirstTurn, false, null, cancellation);
        } catch (Exception e) {
            failTurn(task, task.progress(), e);
            return;
        }
        if (turn.cancelled()) {
            settle(task, TaskStatus.STOPPED, task.progress(), null, turn.cost());
        } else if (turn.needsConfirmation()) {
            settle(task, TaskStatus.NEEDS_CONFIRMATION, task.progress(), null, turn.cost());
        } else {
            settle(task, TaskStatus.DONE, 100, null, turn.cost());
        }
    }

    private void runTurn(Task task, String prompt, String agentSessionId, boolean sessionFirstTurn,
                         boolean wrapBriefPrompt, Cancellation cancellation) {
        AtomicInteger progress = new AtomicInteger(Math.max(task.progress(), 10));
        TurnResult turn;
        try {
            turn = executeTurn(task, prompt, agentSessionId, sessionFirstTurn, wrapBriefPrompt,
                    () -> nudgeProgress(task, progress), cancellation);
        } catch (Exception e) {
            failTurn(task, progress.get(), e);
            return;
        }
        if (turn.cancelled()) {
            settle(task, TaskStatus.STOPPED, progress.get(), null, turn.cost());
        } else if (turn.needsConfirmation() && !onItsOwn(task)) {
            settle(task, TaskStatus.NEEDS_CONFIRMATION, 50, null, turn.cost());
        } else if (splits(task) && handedOutWork(task)) {
            // Its subtasks run (some may already be done); it sums up once they all are.
            settle(task, TaskStatus.WAITING, 50, null, turn.cost());
        } else if (splits(task) && general() != null && harnessState(task.id()).isPresent()) {
            concludeComplex(task, turn, agentSessionId, cancellation);
        } else {
            settle(task, TaskStatus.DONE, 100, null, turn.cost());
        }
    }

    /**
     * A complex task's conclusion is checked like a general task's work before it is delivered: a failed check sends
     * it back for another summing-up turn (in its own session), a couple of times at most.
     */
    private void concludeComplex(Task task, TurnResult turn, String agentSessionId, Cancellation cancellation) {
        com.superagent.task.harness.general.GeneralHarness general = general();
        com.superagent.plugin.api.HarnessState state = harnessState(task.id()).orElseThrow();
        com.superagent.plugin.api.HarnessRun run = new com.superagent.plugin.api.HarnessRun(harnessHost, task, state, null,
                cancellation);
        String again;
        try {
            again = general.checkSummary(run, turn.finalText());
        } catch (RuntimeException e) {
            failTurn(task, 90, e);
            return;
        }
        if (run.settled()) {
            return; // stopped while checking
        }
        if (again != null) {
            addSpend(task.id(), turn.cost());
            runStore.appendMessage(new ChatMessage(UUID.randomUUID().toString(), task.id(), MessageRole.USER, again, Instant.now()));
            runTurn(task, again, agentSessionId, false, false, cancellation);
            return;
        }
        String output = com.superagent.task.harness.general.GeneralHarness.summaryOutput(state, turn.finalText());
        // The checker's words were the last said: the conclusion is what the task came to.
        lastReply.put(task.id(), output);
        runStore.appendMessage(new ChatMessage(UUID.randomUUID().toString(), task.id(), MessageRole.ASSISTANT, output, Instant.now()));
        settle(task, TaskStatus.DONE, 100, null, turn.cost());
    }

    private com.superagent.task.harness.general.GeneralHarness general() {
        return harnesses.get(com.superagent.task.harness.general.GeneralHarness.KIND)
                instanceof com.superagent.task.harness.general.GeneralHarness g ? g : null;
    }

    /** Whether the task's kind comes from a plugin the company has turned off (existing tasks stay viewable, not runnable). */
    private boolean pluginOff(Task task) {
        return pluginAvailability != null && task.flow() != null && !pluginAvailability.enabled(task.flow())
                && (harnesses.containsKey(task.flow()) || splitters.containsKey(task.flow()));
    }

    /**
     * The harness a task runs under, if any. One that runs in the task's own session only takes tasks created with
     * its state: a general task from before it keeps running single-pass.
     */
    private com.superagent.plugin.api.TaskHarness harnessFor(Task task) {
        com.superagent.plugin.api.TaskHarness h = harnesses.get(task.flow());
        return h == null || h.usesTaskSession() && harnessState(task.id()).isEmpty() ? null : h;
    }

    /** Where tasks that work on code can work, from the plugin that says so; null when no plugin does. */
    public String codeTargets(String owner, String agentId) {
        for (com.superagent.plugin.api.TaskHarness h : harnesses.values()) {
            String targets = h.targets(owner, agentId);
            if (targets != null) {
                return targets;
            }
        }
        return null;
    }

    /** Whether this kind's tasks work on code (their confirmations are the user's own). */
    public boolean codes(String kind) {
        return kind != null && harnesses.containsKey(kind.strip().toLowerCase(java.util.Locale.ROOT))
                && harnesses.get(kind.strip().toLowerCase(java.util.Locale.ROOT)).codes();
    }

    /**
     * A complex task and its subtasks run without stopping for the user: they were told to go with their recommended
     * option, and a question one asks anyway is taken as its answer.
     */
    private boolean onItsOwn(Task task) {
        return splits(task) || isSubtask(task.id());
    }

    // --- harness-run tasks ---

    /** The task's flow record, as its flow's own state class. */
    private java.util.Optional<com.superagent.plugin.api.HarnessState> harnessState(String taskId) {
        return phaseStore.findPhasesJson(taskId).filter(com.superagent.plugin.api.HarnessState::isState).map(json -> {
            com.superagent.plugin.api.HarnessState plain = com.superagent.plugin.api.HarnessState.fromJson(json);
            com.superagent.plugin.api.TaskHarness h = harnesses.get(plain.harness);
            return h == null || h.stateType() == com.superagent.plugin.api.HarnessState.class ? plain
                    : com.superagent.plugin.api.HarnessState.fromJson(json, h.stateType());
        });
    }

    /**
     * How the task's reviews have been going, for the reviewer that looks next: the failed reviews in a row at the
     * end, and the bug-level issues the latest one listed. No review yet (or none failed): no reason to strengthen it.
     */
    static com.superagent.core.task.TaskModelSelector.ReviewSignal reviewSignal(
            com.superagent.plugin.api.HarnessState state) {
        if (state == null || state.reviews == null || state.reviews.isEmpty()) {
            return com.superagent.core.task.TaskModelSelector.ReviewSignal.NONE;
        }
        int failed = 0;
        int lastBlocking = 0;
        for (int i = state.reviews.size() - 1; i >= 0; i--) {
            com.superagent.plugin.api.HarnessState.ReviewRound round = state.reviews.get(i);
            if (failed == 0) {
                lastBlocking = round.passed() ? 0 : round.blocking();
            }
            if (round.passed()) {
                break;
            }
            failed++;
        }
        return new com.superagent.core.task.TaskModelSelector.ReviewSignal(failed, lastBlocking);
    }

    private static final com.fasterxml.jackson.databind.ObjectMapper PARTS_JSON = new com.fasterxml.jackson.databind.ObjectMapper();

    private static final int TOOL_HEAD = 8_000;
    private static final int TOOL_TAIL = 2_000;

    /** A tool's output kept short enough for the run log: its ends, and how much was left out. */
    private static String forStorage(com.superagent.core.chat.AgentEventType type, String payload) {
        if (type != com.superagent.core.chat.AgentEventType.TOOL_RESULT
                || payload == null || payload.length() <= TOOL_HEAD + TOOL_TAIL) {
            return payload;
        }
        return payload.substring(0, TOOL_HEAD)
                + "\n…（已省略 " + (payload.length() - TOOL_HEAD - TOOL_TAIL) + " 个字符，共 " + payload.length() + "）…\n"
                + payload.substring(payload.length() - TOOL_TAIL);
    }

    /**
     * Writes a flow's state, keeping its big parts (a coding task's per-file diffs) beside it rather than inside the
     * JSON the page loads on every poll.
     */
    private void saveHarness(String taskId, com.superagent.plugin.api.HarnessState state) {
        phaseStore.save(taskId, state.toJson());
        com.superagent.plugin.api.TaskHarness h = harnesses.get(state.harness);
        java.util.Map<String, String> parts = h == null ? java.util.Map.of() : h.parts(state);
        try {
            phaseStore.saveDiffs(taskId, parts == null || parts.isEmpty() ? null : PARTS_JSON.writeValueAsString(parts));
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException("Unreadable harness parts: " + e.getMessage(), e);
        }
    }

    private java.util.Map<String, String> harnessParts(String taskId) {
        return phaseStore.findDiffsJson(taskId).map(json -> {
            try {
                return PARTS_JSON.readValue(json, new com.fasterxml.jackson.core.type.TypeReference<java.util.Map<String, String>>() {
                });
            } catch (Exception e) {
                return java.util.Map.<String, String>of();
            }
        }).orElse(java.util.Map.of());
    }

    private void driveHarness(Task task, com.superagent.plugin.api.TaskHarness harness, String reply,
                              String agentSessionId, boolean sessionFirstTurn, Cancellation cancellation) {
        com.superagent.plugin.api.HarnessState state = harnessState(task.id()).orElseGet(() -> {
            com.superagent.plugin.api.HarnessState s = harness.start(task, (String) null);
            saveHarness(task.id(), s);
            return s;
        });
        if (reply == null && state.pendingReply != null) {
            reply = state.pendingReply; // given while it was requeued on a stronger model
            state.pendingReply = null;
            saveHarness(task.id(), state);
        }
        if (harness.usesTaskSession()) {
            state.conversation = agentSessionId; // the pool's session: it changes when the task moves to a new one
            state.conversationStarted = !sessionFirstTurn;
        }
        if (state.finished() && reply != null && !harness.reopens()) {
            String text = "这个任务已经交付了（" + (state.deliveryNote == null ? "已完成" : state.deliveryNote)
                    + "）。要接着改，请在任务上点「接着做」新建一个任务，它会从这次的结果开始。";
            runStore.appendMessage(new ChatMessage(UUID.randomUUID().toString(), task.id(), MessageRole.ASSISTANT, text, Instant.now()));
            settle(task, TaskStatus.DONE, 100, null, BigDecimal.ZERO);
            return;
        }
        // The harness works in its own directory (a worktree or clone), which the session pool never sees: the task
        // row keeps the pool's workspace, so no other task can be scheduled into this one.
        Task working = state.dir == null ? task : task.withWorkspaceDir(state.dir);
        harness.drive(new com.superagent.plugin.api.HarnessRun(harnessHost, working, state, reply, cancellation));
    }

    private com.superagent.core.security.AgentActionRecorder actions; // null in tests: nothing recorded

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setActions(com.superagent.core.security.AgentActionRecorder actions) {
        this.actions = actions;
    }

    private com.superagent.platform.security.ProtectedOperations protectedOps; // null in tests: nothing recorded

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setProtectedOps(com.superagent.platform.security.ProtectedOperations protectedOps) {
        this.protectedOps = protectedOps;
    }

    final com.superagent.plugin.api.HarnessHost harnessHost = new com.superagent.plugin.api.HarnessHost() {
        @Override
        public String protectedBegin(Task task, String step, String key, String tool, String target, String params,
                                     String contentVersion) {
            if (protectedOps == null) {
                return null;
            }
            // Same task, same operation: a retry finds the row recorded before (docs §5.4).
            return protectedOps.open(task.id() + ":" + key, task.id(), step, task.createdBy(), "company", tool,
                    target, params, contentVersion, false).id();
        }

        @Override
        public boolean protectedClaim(String id) {
            return protectedOps == null || protectedOps.claim(id);
        }

        @Override
        public void protectedFinish(String id, String outcome, String result) {
            if (protectedOps == null || id == null) {
                return;
            }
            if ("SUCCEEDED".equals(outcome)) {
                protectedOps.succeed(id, null, result);
            } else if ("UNKNOWN".equals(outcome)) {
                protectedOps.unknown(id, result);
            } else {
                protectedOps.fail(id, result);
            }
        }

        @Override
        public void action(Task task, String system, String tool, String access, String target, String outcome,
                           String reason) {
            if (actions == null) {
                return;
            }
            try {
                String agentId = taskAgents == null ? null : taskAgents.agentOf(task.id()).orElse(null);
                actions.record(new com.superagent.core.security.AgentAction(UUID.randomUUID().toString(), Instant.now(),
                        task.createdBy(), agentId, "task", null, task.id(), null, system, tool, access,
                        target != null && target.length() > 255 ? target.substring(0, 255) : target, outcome,
                        reason != null && reason.length() > 500 ? reason.substring(0, 500) : reason, null));
            } catch (RuntimeException e) {
                // the security log must never break the work
            }
        }

        @Override
        public Turn turn(Task task, String prompt, String conversation, boolean first, String label, Cancellation c) {
            if (shuttingDown) {
                markInterrupted(task.id()); // the next step waits for the restart instead of starting now
                return new Turn(null, BigDecimal.ZERO, true);
            }
            TurnResult r = executeTurn(task, prompt, conversation, first, false, null, c, label);
            addSpend(task.id(), r.cost());
            return new Turn(r.finalText(), r.cost(), r.cancelled(), r.hitBudget(), r.permissionDenied(), r.contextTokens());
        }

        @Override
        public Turn turnOn(Task task, Model model, String prompt, String conversation, String label, Cancellation c) {
            Task on = model == null || !runners.containsKey(AgentType.fromString(model.cli())) ? task
                    : task.withModel(model.model(), AgentType.fromString(model.cli()), task.tier());
            // It judges what it's shown: it may read, never change the work or reach out (files, MCP, connectors).
            TurnResult r = executeTurn(on, prompt, conversation, true, false, null, c, label, true, true);
            addSpend(task.id(), r.cost());
            return new Turn(r.finalText(), r.cost(), r.cancelled(), r.hitBudget(), r.permissionDenied(), r.contextTokens());
        }

        @Override
        public Turn readOnlyOn(Task task, Model model, String prompt, String conversation, boolean first, String label,
                               Cancellation c) {
            return readOnlyOn(task, model, prompt, conversation, first, label, 0, c);
        }

        @Override
        public Turn readOnlyOn(Task task, Model model, String prompt, String conversation, boolean first, String label,
                               int maxTools, Cancellation c) {
            Task on = model == null || !runners.containsKey(AgentType.fromString(model.cli())) ? task
                    : task.withModel(model.model(), AgentType.fromString(model.cli()), task.tier());
            TurnResult r = executeTurn(on, prompt, conversation, first, false, null, c, label, true, true, maxTools);
            addSpend(task.id(), r.cost());
            return new Turn(r.finalText(), r.cost(), r.cancelled(), r.hitBudget(), r.permissionDenied(), r.contextTokens());
        }

        @Override
        public Turn turnOn(Task task, Model model, String prompt, String conversation, boolean first, String label, Cancellation c) {
            if (model == null || !runners.containsKey(AgentType.fromString(model.cli()))) {
                return turn(task, prompt, conversation, first, label, c);
            }
            Task on = task.withModel(model.model(), AgentType.fromString(model.cli()), task.tier());
            // It does the work (a fix round), so it gets the working tools; the short label says which model did it.
            TurnResult r = executeTurn(on, prompt, conversation, first, false, null, c,
                    label == null ? null : label + " · " + model.model());
            addSpend(task.id(), r.cost());
            return new Turn(r.finalText(), r.cost(), r.cancelled(), r.hitBudget(), r.permissionDenied(), r.contextTokens());
        }

        @Override
        public Turn turnOn(Task task, Model model, String prompt, String conversation, boolean first, String label,
                           int maxTools, Cancellation c) {
            Task on = model == null || !runners.containsKey(AgentType.fromString(model.cli())) ? task
                    : task.withModel(model.model(), AgentType.fromString(model.cli()), task.tier());
            TurnResult r = executeTurn(on, prompt, conversation, first, false, null, c,
                    label == null ? null : (model == null ? label : label + " · " + model.model()),
                    false, false, maxTools);
            addSpend(task.id(), r.cost());
            return new Turn(r.finalText(), r.cost(), r.cancelled(), r.hitBudget(), r.permissionDenied(), r.contextTokens());
        }

        @Override
        public java.util.Optional<Model> checkerModel(Task task) {
            if (selector == null) {
                return java.util.Optional.empty();
            }
            // Another model than the one that did the work where there is one: the cheapest of them.
            Set<String> clis = runners.keySet().stream().map(AgentType::cliName).collect(java.util.stream.Collectors.toSet());
            var choice = selector.checker(tasks.findTask(task.id()).orElse(task), clis)
                    .filter(c -> c.model() != null && c.cli() != null && runners.containsKey(AgentType.fromString(c.cli())))
                    .map(c -> c.withPurpose(com.superagent.core.task.TaskModelChoice.FOR_CHECK));
            choice.ifPresent(TaskService.this::recordChoice);
            return choice.map(c -> new Model(c.model(), c.cli()));
        }

        @Override
        public Model fixerModel(Task task) {
            if (selector == null) {
                return null;
            }
            Set<String> clis = runners.keySet().stream().map(AgentType::cliName).collect(java.util.stream.Collectors.toSet());
            var choice = selector.fixer(tasks.findTask(task.id()).orElse(task), clis)
                    .filter(c -> c.model() != null && c.cli() != null && runners.containsKey(AgentType.fromString(c.cli())))
                    .map(c -> c.withPurpose(com.superagent.core.task.TaskModelChoice.FOR_FIX));
            choice.ifPresent(TaskService.this::recordChoice);
            return choice.map(c -> new Model(c.model(), c.cli())).orElse(null);
        }

        @Override
        public Model plannerModel(Task task) {
            // On an employee's own computer the CLI runs on their own sign-in and default model: there is no cheaper
            // company model to plan on, so the spec is written by the task's own CLI.
            if (selector == null || (personalRuns != null && personalRuns.ownerOf(task.workspaceDir()).isPresent())) {
                return null;
            }
            Set<String> clis = runners.keySet().stream().map(AgentType::cliName).collect(java.util.stream.Collectors.toSet());
            var choice = selector.planner(tasks.findTask(task.id()).orElse(task), clis)
                    .filter(c -> c.model() != null && c.cli() != null && runners.containsKey(AgentType.fromString(c.cli())))
                    .map(c -> c.withPurpose(com.superagent.core.task.TaskModelChoice.FOR_SPEC));
            choice.ifPresent(TaskService.this::recordChoice);
            return choice.map(c -> new Model(c.model(), c.cli())).orElse(null);
        }

        @Override
        public String requirement(Task task) {
            return requirementLinks == null ? null : requirementLinks.textOf(task.id()).orElse(null);
        }

        @Override
        public String brief(Task task, boolean first) {
            String wrapped = wrapBrief(task, task.brief()).replace(SELF_CHECK, PLATFORM_CHECK);
            return first ? wrapped : NEW_TASK_NOTE + "\n\n" + wrapped;
        }

        @Override
        public boolean onItsOwn(Task task) {
            return TaskService.this.onItsOwn(task);
        }

        @Override
        public com.superagent.core.proxyconfirm.ProxyConfirmGate.Decision proxyDecide(Task task,
                com.superagent.core.proxyconfirm.ConfirmType type, java.util.Map<String, Object> facts) {
            return proxyConfirmGate == null ? com.superagent.core.proxyconfirm.ProxyConfirmGate.Decision.refer(null)
                    : proxyConfirmGate.decide(task.createdBy(), projectOf(task).orElse(null), type, "task", task.id(), facts);
        }

        @Override
        public com.superagent.core.writing.StyleLexicon styleLexicon() {
            return styleGuide == null ? null : styleGuide.lexicon();
        }

        @Override
        public List<Produced> produced(Task task) {
            return producedFiles(task);
        }

        @Override
        public Materials materials(Task task) {
            return materialsOf(task);
        }

        @Override
        public Map<String, String> notes(Task task) {
            return noteStore == null ? Map.of() : noteStore.notes(task.id());
        }

        @Override
        public Task workIn(Task task, String dir) {
            return task.withWorkspaceDir(dir);
        }

        @Override
        public void progress(Task task, int percent) {
            persistProgress(task.id(), percent);
        }

        @Override
        public void note(Task task, String text) {
            runStore.appendEvent(AgentEvent.of(task.id(), Long.MAX_VALUE, AgentEventType.SYSTEM, text));
        }

        @Override
        public void ask(Task task, String text) {
            String line = CONFIRM_MARKER + ": " + text;
            runStore.appendEvent(AgentEvent.of(task.id(), Long.MAX_VALUE, AgentEventType.TEXT, line));
            runStore.appendMessage(new ChatMessage(UUID.randomUUID().toString(), task.id(), MessageRole.ASSISTANT, line,
                    Instant.now()));
            lastReply.put(task.id(), text); // what the chat that set it off is told it waits on
        }

        @Override
        public void tell(Task task, String text) {
            note(task, text);
            if (events != null && !isSubtask(task.id())) {
                events.publishEvent(new NoticeEvents.TaskNote(task.id(), task.createdBy(), task.title(), text));
            }
        }

        @Override
        public void save(Task task, com.superagent.plugin.api.HarnessState state) {
            saveHarness(task.id(), state);
        }

        @Override
        public void quality(Task task, com.superagent.core.observability.QualityType type, double value, String source) {
            recordQuality(task.id(), type, value, source);
        }

        @Override
        public void settle(Task task, TaskStatus status, int progress, String output, String error) {
            settle(task, status, progress, output, error, false);
        }

        @Override
        public void settle(Task task, TaskStatus status, int progress, String output, String error, boolean repeated) {
            settle(task, status, progress, output, error, repeated, true);
        }

        @Override
        public void settle(Task task, TaskStatus status, int progress, String output, String error, boolean repeated,
                           boolean escalate) {
            Task stored = tasks.findTask(task.id()).orElse(task);
            if (output != null) {
                lastReply.put(task.id(), output); // the delivered summary, not the reviewer's last words
                runStore.appendMessage(new ChatMessage(UUID.randomUUID().toString(), task.id(), MessageRole.ASSISTANT,
                        output, Instant.now()));
            }
            TaskService.this.settle(stored, status, progress, error, BigDecimal.ZERO, repeated, escalate);
        }

        @Override
        public java.util.Optional<String> connectorToken(String connectorId, String owner) {
            return connectors == null ? java.util.Optional.empty() : connectors.userToken(connectorId, owner);
        }

        @Override
        public String setting(String kind, String key) {
            return pluginSettings == null ? null : pluginSettings.value(kind, key);
        }

        @Override
        public java.util.Optional<String> connectorSite(String connectorId, String owner) {
            return connectors == null ? java.util.Optional.empty() : connectors.authorizedSite(connectorId, owner);
        }

        @Override
        public Path workRoot() {
            return com.superagent.core.tenant.TenantPaths.of(workspaceRoot);
        }

        @Override
        public CodeMachine codeMachine(Task task, String localPath) {
            // A task's code goes where the task was decided to run.
            return codeMachine(task, localPath, task == null ? null : task.createdBy(),
                    task != null && runLocations != null ? runLocations.forTask(task.id()) : null);
        }

        @Override
        public CodeMachine codeMachineFor(String owner, String localPath) {
            // A repository on someone's computer is only reached there.
            return codeMachine(null, localPath, owner, localPath != null ? com.superagent.worker.hub.RunLocations.MY_COMPUTER : null);
        }

        private CodeMachine codeMachine(Task task, String localPath, String owner, String runOn) {
            java.util.Optional<com.superagent.worker.hub.WorkspacePlacement.CodeMachine> on = placement == null
                    ? java.util.Optional.empty()
                    : java.util.Optional.of(placement.forCode(localPath, task == null || task.agentType() == null ? null : task.agentType().cliName(),
                            owner, runOn));
            return on.map(m -> new CodeMachine(m.worker(), m.workRoot(),
                            m.codeRoots().stream().map(java.nio.file.Path::of).toList(), m.name()))
                    .orElseGet(() -> new CodeMachine(null, workRoot().toString(), java.util.List.of()));
        }

        @Override
        public boolean machineUp(String path) {
            return placement == null || path == null || com.superagent.core.workspace.WorkspaceRef.of(path).isLocal()
                    || placement.usable(path);
        }

        @Override
        public java.util.Optional<String> projectOf(Task task) {
            return projects == null ? java.util.Optional.empty() : projects.projectOfTask(task.id());
        }

        @Override
        public void progressNote(Task task, String text) {
            note(task, text);
        }

        @Override
        public List<String> projectRepos(Task task) {
            // The project's repositories, and where the task's owner keeps them on their own computer.
            return projectOf(task).map(p -> projects.reposOfTask(task.id()).stream()
                    .flatMap(r -> java.util.stream.Stream.concat(java.util.stream.Stream.of(r.location()),
                            projects.localRepoPath(p, r.location(), task.createdBy()).stream()))
                    .toList()).orElse(null);
        }

        @Override
        public void mergeApprovalReset(Task task, String sha) {
            Task now = tasks.findTask(task.id()).orElse(null);
            if (now != null && now.mergeState() == MergeState.MERGED) {
                tasks.save(now.withMergeState(MergeState.PENDING, Instant.now(), null, null,
                        "批准后内容又变了（提交 " + (sha == null ? "?" : sha.length() > 8 ? sha.substring(0, 8) : sha)
                                + "），需要重新确认"));
            }
        }

        @Override
        public String mergeRole(Task task, String repo) {
            String projectId = projects == null ? null : projects.projectOfTask(task.id()).orElse(null);
            ProjectRepo r = projectId == null ? null
                    : projectRepo(projects.reposOfTask(task.id()), projectId, repo, task.createdBy());
            return r == null ? null : r.mergeRole();
        }

        @Override
        public void spent(Task task, BigDecimal usd) {
            addSpend(task.id(), usd);
        }

        @Override
        public Turn reviewTurn(Task task, Model model, String prompt, String conversation, String label, Cancellation c) {
            return reviewTurn(task, model, prompt, conversation, label, 0, c);
        }

        @Override
        public Turn reviewTurn(Task task, Model model, String prompt, String conversation, String label, int maxTools,
                               Cancellation c) {
            AgentType type = model == null || model.cli() == null ? null : AgentType.fromString(model.cli());
            Task on = type == null || !runners.containsKey(type) ? task : task.withModel(model.model(), type, task.tier());
            if (shuttingDown) {
                markInterrupted(task.id());
                return new Turn(null, BigDecimal.ZERO, true);
            }
            // A review judges what it is shown: it reads the change and the sources around it, never runs anything.
            // maxTools ends an exploration that goes round in circles before it costs a model call per file.
            TurnResult r = executeTurn(on, prompt, conversation, true, false, null, c, label, true, true, maxTools);
            addSpend(on.id(), r.cost());
            return new Turn(r.finalText(), r.cost(), r.cancelled(), r.hitBudget(), r.permissionDenied(), r.contextTokens());
        }

        @Override
        public java.util.Optional<com.superagent.core.task.TaskModelChoice> reviewer(Task task) {
            if (selector == null) {
                return java.util.Optional.empty();
            }
            Task now = tasks.findTask(task.id()).orElse(task);
            // On an employee's own computer a review runs there too, on a CLI's own sign-in: one that can, and is there.
            boolean own = personalRuns != null && personalRuns.ownerOf(now.workspaceDir()).isPresent();
            List<String> there = own && placement != null ? placement.runnersOnTheirComputer(now.createdBy()) : null;
            Set<String> clis = runners.entrySet().stream()
                    .filter(e -> !own || (e.getValue().runsOnOwnSignIn() && (there == null || there.contains(e.getKey().cliName()))))
                    // A company run needs a key for that CLI; a model a key happens to list under another protocol
                    // (a gemini model on an OpenAI-compatible key) would only fail when the turn starts.
                    .filter(e -> own || credentials == null || credentials.hasOwnKey(e.getKey().cliName()))
                    .map(e -> e.getKey().cliName()).collect(java.util.stream.Collectors.toSet());
            com.superagent.core.task.TaskModelSelector.ReviewSignal review = harnessState(now.id())
                    .map(TaskService::reviewSignal)
                    .orElse(com.superagent.core.task.TaskModelSelector.ReviewSignal.NONE);
            java.util.Optional<com.superagent.core.task.TaskModelChoice> picked = selector.reviewer(now,
                    com.superagent.core.task.TaskModelSelector.ReviewPurpose.REVIEW, clis, review);
            java.util.Optional<com.superagent.core.task.TaskModelChoice> chosen = own
                    ? ownReviewer(now, picked, there == null ? List.of() : there.stream().filter(clis::contains).toList())
                    : picked;
            return chosen.map(c -> c.withPurpose(com.superagent.core.task.TaskModelChoice.FOR_REVIEW));
        }

        @Override
        public void recordChoice(com.superagent.core.task.TaskModelChoice choice) {
            TaskService.this.recordChoice(choice);
        }

        @Override
        public BigDecimal spend(Task task) {
            BigDecimal spent = tasks.findTask(task.id()).map(Task::spend).orElse(task.spend());
            return spent == null ? BigDecimal.ZERO : spent;
        }

    };

    /** What an independent check may use: reading only (with permissions not skipped, nothing else runs). */
    static final List<String> READ_ONLY_TOOLS = List.of("Read", "Grep", "Glob");
    /**
     * How much a judging turn (review, check) may think before it answers. It reads the change and reports; the verdict
     * is reached in a few thousand tokens of thinking, and what it thinks beyond that is billed as output and waited on.
     * Set on the Claude CLI as {@code MAX_THINKING_TOKENS}.
     */
    static final int REVIEW_THINKING_TOKENS = 6_000;
    /** A working turn ends on its own once its tools have reported this many write-permission refusals. */
    static final int PERMISSION_DENIAL_STOP = 2;
    private static final String SELF_CHECK = "交付前自己检查一遍是否满足要求。";
    private static final String PLATFORM_CHECK = "做完后平台会按验收清单独立检查。";
    private static final java.util.regex.Pattern MATERIAL = java.util.regex.Pattern.compile("→ 文件 ([0-9a-f-]{36})（([^）]+)）");
    private static final int PRODUCED_TEXT_BYTES = 2 * 1024 * 1024;

    /** Tools that change files, as the CLIs name them (Claude, Qwen, Codex, Gemini, ACP agents). */
    private static final Set<String> FILE_WRITING_TOOLS = Set.of("edit", "multiedit", "write", "writefile", "write_file",
            "notebookedit", "notebook_edit", "apply_patch", "str_replace", "search_replace", "edit_file", "create_file",
            "replace", "write_text_file");

    /** Whether a TOOL_USE label ("Edit", "WriteFile: a.txt", "apply_patch …") names a tool that changes files. */
    static boolean writesFiles(String toolUse) {
        String name = firstWord(toolUse).toLowerCase(java.util.Locale.ROOT);
        return FILE_WRITING_TOOLS.contains(name);
    }

    private static String firstWord(String toolUse) {
        if (toolUse == null) {
            return "";
        }
        String s = toolUse.strip();
        int end = 0;
        while (end < s.length() && (Character.isLetterOrDigit(s.charAt(end)) || s.charAt(end) == '_')) {
            end++;
        }
        return s.substring(0, end);
    }

    /** The error-code tokens match only as whole words: "FileAccess" contains "eacces". */
    private static final java.util.regex.Pattern PERMISSION_REFUSAL = java.util.regex.Pattern.compile(
            "(?<![A-Za-z0-9_])(eperm|eacces)(?![A-Za-z0-9_])|operation not permitted|permission denied|permissionerror",
            java.util.regex.Pattern.CASE_INSENSITIVE);

    /**
     * A tool result that is itself an operating-system refusal (EPERM/EACCES/"operation not permitted"), not source
     * code, a file listing or a log that merely quotes those words.
     */
    static boolean permissionFailure(String payload) {
        if (payload == null) {
            return false;
        }
        String s = payload.stripLeading();
        if (s.isEmpty()) {
            return false;
        }
        String head = s.length() > 400 ? s.substring(0, 400) : s;
        if (!PERMISSION_REFUSAL.matcher(head).find()) {
            return false;
        }
        // Line-numbered listings (Read, grep), diffs and source text mention the words without being a refusal.
        return !(head.startsWith("diff --git") || head.startsWith("package ") || head.startsWith("import ")
                || head.matches("(?s)^\\s*\\d+[\\t:→-].*"));
    }

    /** The files a task handed over (a complex task's include its subtasks'), with the text of the textual ones. */
    private List<com.superagent.plugin.api.HarnessHost.Produced> producedFiles(Task task) {
        if (files == null) {
            return List.of();
        }
        List<String> ids = new ArrayList<>(List.of(task.id()));
        if (splits(task)) {
            children(task.id()).forEach(k -> ids.add(k.id()));
        }
        List<com.superagent.plugin.api.HarnessHost.Produced> out = new ArrayList<>();
        for (String id : ids) {
            for (com.superagent.api.file.WorkFileDto f : files.listForTask(task.createdBy(), id)) {
                if (com.superagent.core.file.WorkFile.ORIGIN_UPLOAD.equals(f.origin())
                        || com.superagent.core.file.WorkFile.LINK.equals(f.storage())) {
                    continue; // what the user gave it, not what it made
                }
                out.add(new com.superagent.plugin.api.HarnessHost.Produced(f.id(), f.name(), f.mimeType(), f.size(),
                        textOf(f, task.createdBy())));
            }
        }
        return out;
    }

    private String textOf(com.superagent.api.file.WorkFileDto f, String owner) {
        String name = f.name().toLowerCase(java.util.Locale.ROOT);
        boolean text = (f.mimeType() != null && f.mimeType().startsWith("text/"))
                || name.matches(".*\\.(md|markdown|txt|csv|json|srt|vtt|html?|xml|ya?ml)$");
        if (!text || f.size() > PRODUCED_TEXT_BYTES) {
            return null;
        }
        try (java.io.InputStream in = files.content(f.id(), owner).resource().getInputStream()) {
            return new String(in.readNBytes(PRODUCED_TEXT_BYTES), StandardCharsets.UTF_8);
        } catch (IOException | RuntimeException e) {
            log.debug("could not read file {} for the check: {}", f.id(), e.getMessage());
            return null;
        }
    }

    /**
     * Whether a task got at its materials: the files its links were read into when it was created (named in its brief)
     * should each have been fetched or read by its runs (file_pull, file_read, as the control plane served
     * them), and no read_link of its may have failed. Never judged from its workspace (v0.4 §3).
     */
    private com.superagent.plugin.api.HarnessHost.Materials materialsOf(Task task) {
        Map<String, String> given = materials(task.brief());
        Set<String> fetched = fileUses == null ? Set.of() : fileUses.fetched(task.id());
        List<String> unfetched = given.entrySet().stream().filter(e -> !fetched.contains(e.getKey())).map(Map.Entry::getValue).toList();
        return new com.superagent.plugin.api.HarnessHost.Materials(List.copyOf(given.values()), unfetched,
                unreadableLinks(runStore.listEvents(task.id())));
    }

    /** The materials a brief names, id → name. */
    static Map<String, String> materials(String brief) {
        Map<String, String> out = new java.util.LinkedHashMap<>();
        java.util.regex.Matcher m = MATERIAL.matcher(brief == null ? "" : brief);
        while (m.find()) {
            out.put(m.group(1), m.group(2));
        }
        return out;
    }

    private static final java.util.regex.Pattern LINK_FAILED = java.util.regex.Pattern.compile("读不到 (\\S+?)：");
    private static final java.util.regex.Pattern LINK_READ = java.util.regex.Pattern.compile("《[^》\\n]*》\\s*来源：(\\S+)");

    /**
     * The links whose last read_link failed: a link that failed once and was read afterwards (a retry, the next
     * round) counts as read.
     */
    static List<String> unreadableLinks(List<AgentEvent> events) {
        Map<String, String> last = new java.util.LinkedHashMap<>(); // link → the way it was last given
        Map<String, Boolean> ok = new HashMap<>();
        for (AgentEvent e : events) {
            if (e.type() != AgentEventType.TOOL_RESULT || e.payload() == null) {
                continue;
            }
            java.util.regex.Matcher read = LINK_READ.matcher(e.payload().strip());
            java.util.regex.Matcher failed = LINK_FAILED.matcher(e.payload());
            if (read.find()) {
                ok.put(linkKey(read.group(1)), true);
            } else if (failed.find()) {
                last.put(linkKey(failed.group(1)), failed.group(1));
                ok.put(linkKey(failed.group(1)), false);
            }
        }
        return last.entrySet().stream().filter(x -> !ok.get(x.getKey())).map(Map.Entry::getValue).toList();
    }

    /** One link however it was written (the reader may hand back its address normalized). */
    private static String linkKey(String url) {
        return url.toLowerCase(java.util.Locale.ROOT).replaceFirst("^https?://", "").replaceFirst("[#].*$", "")
                .replaceFirst("/+$", "");
    }

    private void failTurn(Task task, int progress, Exception e) {
        if (interruptedByShutdown.contains(task.id())) {
            return; // the turn broke because shutdown stopped it, not because it failed
        }
        log.error("task {} failed", task.id(), e);
        String detail = e.getMessage() != null ? e.getMessage() : "task run failed";
        runStore.appendEvent(AgentEvent.of(task.id(), Long.MAX_VALUE, AgentEventType.ERROR, detail));
        if (e instanceof WorkspaceLeftBehind) {
            runStates.find(task.id()).ifPresent(r -> runStates.save(r.exhausted(MAX_ATTEMPTS))); // it'd only fail again
        }
        // An API client error repeats on any model; the next try already gets a fresh session (see recover).
        settle(task, TaskStatus.ERROR, progress, detail, BigDecimal.ZERO, false,
                !(e instanceof WorkspaceLeftBehind) && !com.superagent.plugin.api.ApiErrors.isClientError(detail));
    }

    /**
     * A task from before the Workers, its workspace on this server: nothing runs here now, and its work there isn't on
     * any Worker, so it ends rather than starting over somewhere else. The directory is left as it was.
     */
    static final class WorkspaceLeftBehind extends IllegalStateException {
        WorkspaceLeftBehind(String workspace) {
            super("执行环境已切到执行机器，这个任务的工作区还在服务器本机（" + workspace + "），不能再用：请重新发起这个任务。"
                    + "原工作区没有删除，里面的中间结果可以手工取回");
        }
    }

    private void persistProgress(String taskId, int progress) {
        tasks.findTask(taskId).ifPresent(t -> {
            if (t.status() == TaskStatus.RUNNING) {
                tasks.save(t.withProgress(progress));
            }
        });
    }

    private void addSpend(String taskId, BigDecimal cost) {
        if (cost == null || cost.signum() == 0) {
            return;
        }
        tasks.findTask(taskId).ifPresent(t ->
                tasks.save(t.withSpend((t.spend() == null ? BigDecimal.ZERO : t.spend()).add(cost))));
    }

    private static String firstNonBlank(String s) {
        return s == null || s.isBlank() ? null : s;
    }

    /**
     * Settles to a terminal status, or pauses at NEEDS_CONFIRMATION; then frees the
     * session (terminal) or holds it for the paused task (confirmation) and dispatches
     * any queued work now that a slot is free.
     */
    private void settle(Task task, TaskStatus status, int progress, String error, BigDecimal turnCost) {
        settle(task, status, progress, error, turnCost, false);
    }

    /** {@code repeated}: a stop on the question the user was already told about (published as such, not told again). */
    private void settle(Task task, TaskStatus status, int progress, String error, BigDecimal turnCost, boolean repeated) {
        settle(task, status, progress, error, turnCost, repeated, true);
    }

    /** The same failure, ignoring numbers (ids, counts, times) that differ from run to run. */
    static boolean sameFailure(String before, String now) {
        if (before == null || now == null) {
            return false;
        }
        String a = before.replaceAll("[0-9\\s]", "");
        String b = now.replaceAll("[0-9\\s]", "");
        return !a.isEmpty() && a.substring(0, Math.min(a.length(), 300)).equals(b.substring(0, Math.min(b.length(), 300)));
    }

    /** {@code escalate}: a failure may move the task up a tier; false when a stronger model wouldn't help. */
    private void settle(Task task, TaskStatus status, int progress, String error, BigDecimal turnCost, boolean repeated,
                        boolean escalate) {
        if (interruptedByShutdown.contains(task.id())) {
            log.info("task {} cut short by shutdown: stays RUNNING for the restart to resume", task.id());
            return;
        }
        Task latest = tasks.findTask(task.id()).orElse(task);
        latest = mergeGate(latest, status); // a delivery that stopped for a person is the review queue's
        boolean machineGone = status == TaskStatus.ERROR && itsMachineIsGone(latest);
        if (machineGone) {
            log.info("task {} failed with its Worker gone: retried on another, still on {}", task.id(), latest.model());
            runStore.appendEvent(AgentEvent.of(task.id(), Long.MAX_VALUE, AgentEventType.SYSTEM,
                    "执行机器断开了：这一轮没做完，换一台接着做，模型不变。"));
        }
        if (status == TaskStatus.ERROR && escalate && !machineGone) {
            BigDecimal spent = (latest.spend() == null ? BigDecimal.ZERO : latest.spend())
                    .add(turnCost == null ? BigDecimal.ZERO : turnCost);
            if (escalate(latest.withSpend(spent), error)) {
                return;
            }
        }
        Task next = holdsSession(status)
                ? latest.withStatus(status).withProgress(progress)
                : latest.finished(status, progress, error);
        BigDecimal spend = (latest.spend() == null ? BigDecimal.ZERO : latest.spend())
                .add(turnCost == null ? BigDecimal.ZERO : turnCost);
        tasks.save(next.withSpend(spend));
        log.info("task {} -> {} ({}%), spend={}{}", task.id(), status, next.progress(), spend, repeated ? " (same question)" : "");
        if (status == TaskStatus.DONE && memoryHook != null) {
            // What the task learned that will still matter later goes into the memory of the agent that ran it.
            memoryHook.taskFinished(task.id());
        }
        TaskRunState run = runStates.find(task.id()).orElse(null);
        int attempts = run == null ? 1 : run.attemptCount();
        // Failing the same way twice in a row means a retry can't fix it (the repository, the environment, the
        // platform, or a conversation that stays broken even in a fresh session): more retries would only spend money.
        boolean sameAgain = status == TaskStatus.ERROR && run != null && attempts < MAX_ATTEMPTS && !machineGone
                && sameFailure(latest.error(), error);
        if (sameAgain) {
            runStates.save(run.exhausted(MAX_ATTEMPTS));
        }
        boolean retrying = status == TaskStatus.ERROR && attempts < MAX_ATTEMPTS && !sameAgain;
        boolean userPicked = choices != null && choices.list(task.id()).stream()
                .anyMatch(c -> com.superagent.core.task.TaskModelChoice.BY_USER.equals(c.by()));
        String told = status == TaskStatus.ERROR && !retrying
                ? "模型 " + modelLabel(next) + "，已重试 " + (attempts - 1) + " 次" + (sameAgain ? "（连续两次同样的错误，不再重试）" : "")
                        + "；最后错误：" + (error == null ? "未知" : error)
                        + (userPicked ? "\n创建时指定了模型，不会自动换模型；请换模型后重试。" : "")
                : next.error();
        publish(next, null, repeated, retrying, told);

        synchronized (schedulerLock) {
            TaskSessionPool.Session session = pool.sessionForTask(task.id());
            if (session != null) {
                if (holdsSession(status)) {
                    pool.pause(session);
                } else {
                    pool.release(session);
                }
            }
        }
        tryDispatch(task.createdBy());
        if (isSubtask(task.id()) || status == TaskStatus.WAITING) {
            wake(); // a sibling may start now, or the complex task sum up
        }
    }

    private void wake() {
        Runnable w = wakeScheduler;
        if (w != null) {
            w.run();
        } else {
            sumUpFinished(); // no scheduler (tests): at once
        }
    }

    /** Tells the to-do page (and anyone else listening) the task's status; {@code agentId} only at creation. */
    private void publish(Task t, String agentId) {
        publish(t, agentId, false);
    }

    private void publish(Task t, String agentId, boolean repeated) {
        publish(t, agentId, repeated, false, t.error());
    }

    /** {@code retrying}: a failure the watchdog will retry; the chat hears of it only when the retries run out. */
    private void publish(Task t, String agentId, boolean repeated, boolean retrying, String error) {
        if (events != null && !isSubtask(t.id())) {
            boolean settled = t.status() != TaskStatus.PENDING && t.status() != TaskStatus.RUNNING;
            // Done: its answer; waiting on the user: its question.
            String result = t.status() == TaskStatus.DONE || t.status() == TaskStatus.NEEDS_CONFIRMATION
                    ? lastReply.get(t.id()) : null;
            if (settled) {
                lastReply.remove(t.id());
            }
            events.publishEvent(new NoticeEvents.TaskStatusChanged(t.id(), t.createdBy(), t.title(),
                    t.source().name().toLowerCase(Locale.ROOT), t.status().name().toLowerCase(Locale.ROOT), error,
                    agentId, result, repeated, retrying));
        }
    }

    private void nudgeProgress(Task task, AtomicInteger progress) {
        int current = progress.get();
        int next = Math.min(90, current + 5);
        progress.set(next);
        if (next / 10 != current / 10) { // persist only when a 10% bucket is crossed, to keep writes light
            tasks.findTask(task.id()).ifPresent(t -> {
                if (t.status() == TaskStatus.RUNNING) {
                    tasks.save(t.withProgress(next));
                }
            });
        }
    }

    /** The task's skills index, plus how to hand over files when the run has the file tools. */
    private String taskSystemPrompt(Task task, boolean withTools, boolean independentCheck) {
        String index = skills == null ? null : skills.index(skills.forTask(task.id(), task.createdBy()), withTools);
        String doer = independentCheck ? null : doerPrompt(task); // a checker judges as itself, not as the doer
        String connectorPrompt = connectors == null ? null : connectors.agentPrompt(task.createdBy(), withTools);
        String prompt = join(join(join(doer, projectPrompt(task)), index), connectorPrompt);
        return withToolRules(join(prompt, styleGuidePrompt(task)), withTools);
    }

    /**
     * The company's document standard, for the kinds that write for people: not a flow that says it doesn't (coding
     * writes code; the standard would only add its tokens to every turn).
     */
    String styleGuidePrompt(Task task) {
        com.superagent.plugin.api.TaskHarness h = task.flow() == null ? null : harnesses.get(task.flow());
        return h != null && !h.writesForPeople() ? null : styleGuide(styleGuide, task.title(), task.brief());
    }

    static String styleGuide(com.superagent.core.writing.StyleGuideSource source, String title, String brief) {
        if (source == null) {
            return null;
        }
        boolean technical = com.superagent.core.writing.StyleGuideSource.looksTechnical(title + " " + brief);
        return source.compactGuide(technical).orElse(null);
    }

    /** With the platform tools a run also learns how to hand results over and to settle what it learns. */
    static String withToolRules(String prompt, boolean withTools) {
        return withTools ? join(join(join(prompt, McpGrants.FILES_HINT), McpGrants.SETTLE_HINT), McpGrants.WORK_HINT) : prompt;
    }

    /**
     * The shared context of the project this task is in (brief, index, memory), every turn: a reused session may have
     * run another project's task before, and the context changes while the project goes on.
     */
    private String projectPrompt(Task task) {
        if (projects == null) {
            return null;
        }
        String agentId = taskAgents == null ? null : taskAgents.agentOf(task.id()).orElse(null);
        return projects.context(agentId, task.id()).orElse(null);
    }

    /**
     * Who does this task: the agent that set it off, with its character and memory. Every turn, not only the first:
     * a pool session runs one task after another, and the next may be another agent's.
     */
    private String doerPrompt(Task task) {
        if (doers == null || taskAgents == null) {
            return null;
        }
        return taskAgents.agentOf(task.id()).flatMap(doers::doer).map(d -> {
            StringBuilder sb = new StringBuilder("## 你是谁\n你是「").append(d.name())
                    .append("」，这个任务由你自己执行。");
            if (d.character() != null && !d.character().isBlank()) {
                sb.append("\n\n").append(d.character().strip());
            }
            if (d.memory() != null && !d.memory().isBlank()) {
                sb.append("\n\n## 你的记忆（之前和用户共事时记下的）\n").append(d.memory().strip());
            }
            return sb.toString();
        }).orElse(null);
    }

    private static String join(String a, String b) {
        if (a == null || a.isBlank()) {
            return b;
        }
        return b == null || b.isBlank() ? a : a + "\n\n" + b;
    }

    /**
     * The first turn: a complex task is told to split the work, a subtask that it is one part of a bigger job, and a
     * follow-up first reads what the task it carries on came to.
     */
    private String wrapBrief(Task task, String brief) {
        String body = carryOnFrom(task) + (brief == null ? "" : brief);
        String parent = links == null ? null : links.find(task.id()).map(com.superagent.core.task.TaskLink::parentId).orElse(null);
        if (parent != null) {
            Task p = tasks.findTask(parent).orElse(null);
            if (p != null) {
                com.superagent.plugin.api.SubtaskKind kind = splitter(p);
                return kind == null ? wrapBrief(body) : kind.subtask(p, body);
            }
        }
        if (splits(task)) {
            return splitter(task).plan(body, limits(task));
        }
        return wrapBrief(body);
    }

    /** For a follow-up: the task it carries on and the ones before that (up to five back). */
    private String carryOnFrom(Task task) {
        if (links == null) {
            return "";
        }
        List<ContinuationPrompts.Result> chain = new ArrayList<>();
        String from = links.find(task.id()).map(com.superagent.core.task.TaskLink::continuesFrom).orElse(null);
        Set<String> seen = new java.util.HashSet<>();
        while (from != null && chain.size() < 5 && seen.add(from)) {
            Task before = tasks.findTask(from).orElse(null);
            if (before == null) {
                break;
            }
            chain.add(new ContinuationPrompts.Result(before, lastAnswer(before.id()), before.error()));
            from = links.find(before.id()).map(com.superagent.core.task.TaskLink::continuesFrom).orElse(null);
        }
        return ContinuationPrompts.carryOn(chain);
    }

    private String wrapBrief(String brief) {
        return """
                你在执行一个任务。请先理解下面的任务说明，然后直接完成它；""" + SELF_CHECK + "\n" + """
                如果说明存在歧义，或有需要用户拍板才能继续的关键决策，不要擅自假设——请输出一行以 \
                """ + CONFIRM_MARKER + """
: 开头、后接你的具体问题，然后停止等待用户答复。写清你打算怎么做；有几个选项时列出来，并标出你推荐的那个。\
                问题最后单独一行写用户可以直接点的回复：👉 下一步：回复「…」或「…」（每个都会变成按钮，最多 3 个，第一个放推荐的）。\
                卡在缺工具、缺权限、缺文件这类用户点「确认」也解决不了的事时，按钮写用户能做的事（例如「我上传逐字稿」「停止任务」），不要写「确认继续」。\
                否则请直接完成，并在结尾给出交付总结。
                资料里的链接用 read_link 读。资料读不到时，同样输出一行以 \
                """ + CONFIRM_MARKER + """
: 开头的话停下来，写明哪份资料读不到、原因和用户可以怎么解决；不要在没读到资料的情况下凭猜测继续写。

                任务说明：
                """ + (brief == null ? "" : brief);
    }

    /**
     * As {@link #require}, but also for members of the project the task was made in: they can see every task in it.
     * What they may do to one: {@link #requireCollaborator} (carry it on) and {@link #requireStopper} (stop, delete).
     */
    /** Whether {@code user} may see the task (its creator, or a member of the project it was made in). */
    public boolean canView(String id, String user) {
        return visible(id, user).isPresent();
    }

    private Task requireVisible(String id, String user) {
        Task task = live(id);
        if (access.relation(user, task) == null) {
            throw new TaskNotFoundException(id); // someone else's task reads as "not found"
        }
        if (!access.permits(user, task, TaskPermissions.VIEW)) {
            throw new TaskForbiddenException("公司的权限设置不允许你查看这个任务");
        }
        return task;
    }

    private java.util.Optional<Task> visible(String id, String user) {
        return tasks.findTask(id)
                .filter(t -> t.status() != TaskStatus.DELETED)
                .filter(t -> access.permits(user, t, TaskPermissions.VIEW));
    }

    /**
     * The task {@code user} may move on (reply to, resume, run now, carry on from): its creator's, or one in a project
     * the user is a member of while that project isn't archived. The run stays its creator's (computer, spend).
     */
    private Task requireCollaborator(String id, String user) {
        Task task = live(id);
        if (user == null || !(user.equals(task.createdBy())
                || (projectOf(task) != null && projects.member(projectOf(task), user)))) {
            throw new TaskNotFoundException(id);
        }
        if (!access.permits(user, task, TaskPermissions.USE)) {
            throw new TaskForbiddenException("公司的权限设置不允许你操作这个任务");
        }
        String project = projectOf(task);
        if (project != null && projects.projectArchived(project)) {
            throw new TaskForbiddenException("项目已归档，里面的任务只能查看");
        }
        return task;
    }

    /** The task {@code user} may stop or delete, which can't be taken back: its creator's, or one in a project they own. */
    private Task requireStopper(String id, String user) {
        Task task = live(id);
        if (user != null && user.equals(task.createdBy())) {
            if (!access.permits(user, task, TaskPermissions.MANAGE)) {
                throw new TaskForbiddenException("公司的权限设置不允许你管理这个任务");
            }
            return task;
        }
        String project = projectOf(task);
        if (project == null || !projects.member(project, user)) {
            throw new TaskNotFoundException(id);
        }
        if (!projects.owns(project, user)) {
            throw new TaskForbiddenException("只有任务的创建人和项目负责人能停止或删除它");
        }
        if (!access.permits(user, task, TaskPermissions.MANAGE)) {
            throw new TaskForbiddenException("公司的权限设置不允许你管理这个任务");
        }
        return task;
    }

    private Task live(String id) {
        return tasks.findTask(id).filter(t -> t.status() != TaskStatus.DELETED).orElseThrow(() -> new TaskNotFoundException(id));
    }

    /** The project the task was made in; a subtask belongs to its complex task's. Null outside any project. */
    private String projectOf(Task task) {
        if (projects == null) {
            return null;
        }
        String parent = links == null ? null : links.find(task.id()).map(com.superagent.core.task.TaskLink::parentId).orElse(null);
        String top = parent != null ? parent : task.id();
        return projects.projectOfTask(top).orElse(null);
    }

    /** The live task if it belongs to {@code owner}; anything else — missing or someone else's — is "not found". */
    private Task require(String id, String owner) {
        Task task = tasks.findTask(id)
                .filter(t -> t.status() != TaskStatus.DELETED && t.createdBy() != null && t.createdBy().equals(owner))
                .orElseThrow(() -> new TaskNotFoundException(id));
        if (!access.permits(owner, task, TaskPermissions.MANAGE)) {
            throw new TaskForbiddenException("公司的权限设置不允许你管理这个任务");
        }
        return task;
    }

    // --- mapping / parsing ---

    private static TaskSource parseSource(String value) {
        return value == null || value.isBlank()
                ? TaskSource.TASK_FORM : TaskSource.valueOf(value.trim().toUpperCase());
    }

    private static String cleanTitle(String title) {
        String clean = title == null ? "" : title.trim();
        return clean.isEmpty() ? "Untitled task" : clean;
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    /** The requirements to link: comma-separated keys (#12, external ones), trimmed, no repeats, in the order given. */
    private static List<String> requirements(String raw) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        for (String part : raw.split(",")) {
            String key = part.strip();
            if (!key.isEmpty() && !out.contains(key)) {
                out.add(key);
            }
        }
        return out;
    }

    private TaskDto toDto(Task t) {
        return toDto(t, t.workspaceDir() == null ? null : boundSessionId(t), null, viewsOf(t), true);
    }

    /** List view: session id from the workspace name only, so listing N tasks doesn't cost N run-state reads. */
    private TaskDto toListDto(Task t, Views v) {
        return toDto(t, t.workspaceDir() == null ? null : deriveSessionId(t), null, v, false);
    }

    private TaskDto toDto(Task t, String sessionId, String originMessageId, Views v, boolean withRequirementTitle) {
        List<Task> kids = v.kids(t.id());
        String agentId = v.agentOf(t.id());
        com.superagent.core.task.TaskLink link = v.link(t.id());
        TaskDependencies.Wait wait = waitOf(t, v);
        List<RequirementRef> requirements = List.of();
        String requirement = null;
        if (requirementLinks != null) {
            List<String> labels = requirementLinks.labelsOf(t.id());
            requirement = labels.isEmpty() ? null : labels.get(0);
            if (withRequirementTitle && !labels.isEmpty()) {
                List<String> links = requirementLinks.linksOf(t.id());
                List<String> titles = requirementLinks.titlesOf(t.id());
                List<RequirementRef> refs = new ArrayList<>();
                for (int i = 0; i < labels.size(); i++) {
                    refs.add(new RequirementRef(labels.get(i), i < titles.size() ? titles.get(i) : null,
                            i < links.size() ? links.get(i) : null));
                }
                requirements = refs;
            }
        }
        return new TaskDto(t.id(), t.title(), t.source().name().toLowerCase(),
                t.repo(), t.branch(), t.flow(), t.status().name().toLowerCase(),
                t.progress(), t.spend(), t.model(), t.createdBy(), t.error(),
                t.createdAt(), t.startedAt(), t.finishedAt(), t.updatedAt(),
                t.agentType().name().toLowerCase(), sessionId, t.workspaceDir(), sessionState(t.id(), sessionId), t.tier(),
                originMessageId, link == null ? null : link.parentId(), link == null ? null : link.continuesFrom(),
                v.tags(t.id()), agentId, agentId == null ? null : v.agentName(agentId),
                kids.size(), (int) kids.stream().filter(this::finished).count(), v.totalSpend(t), v.number(t.id()),
                wait == null ? List.of() : TaskDependencies.refs(wait), wait == null ? null : TaskDependencies.blocked(wait),
                workTypeOf(t), pluginLabel(t), splits(t),
                requirement,
                requirements.isEmpty() ? null : requirements.get(0).title(),
                requirements.isEmpty() ? null : requirements.get(0).link(),
                requirements,
                t.assigneeType().name().toLowerCase(),
                t.assigneeUserId(),
                t.humanState() == null ? null : t.humanState().name().toLowerCase(),
                t.mergeState().name().toLowerCase(),
                t.mergedBy(),
                t.mergedAt(),
                t.mergeNote(),
                projects == null ? null : projects.projectOfTask(t.id()).orElse(null));
    }

    /** The name a plugin gives the task's kind, or null for the core's own kinds. */
    private String pluginLabel(Task t) {
        com.superagent.plugin.api.TaskKindPlugin k = t.flow() == null ? null
                : harnesses.containsKey(t.flow()) ? harnesses.get(t.flow()) : splitters.get(t.flow());
        return k == null || k.kind().equals(com.superagent.task.harness.general.GeneralHarness.KIND)
                || k.kind().equals(com.superagent.task.harness.worktype.WorkTypeHarness.KIND) ? null : k.label();
    }

    /** A work type task's work type, from its run's record (only these tasks are read: few, and only their row). */
    private String workTypeOf(Task t) {
        if (!com.superagent.task.harness.worktype.WorkTypeHarness.KIND.equals(t.flow())) {
            return null;
        }
        return harnessState(t.id()).map(s -> s.data.get(com.superagent.task.harness.worktype.WorkTypeHarness.NAME_KEY)).orElse(null);
    }

    /** What a task that hasn't started yet waits for; null for one that has, or that waits for nothing. */
    private TaskDependencies.Wait waitOf(Task t, Views v) {
        if (dependencies == null || t.status() != TaskStatus.PENDING || t.workspaceDir() != null) {
            return null;
        }
        List<com.superagent.core.task.TaskDependency> deps = v.dependencies(t.id());
        return deps.isEmpty() ? null
                : TaskDependencies.wait(deps, d -> tasks.findTask(d).orElse(null), this::finished);
    }

    // --- relations and tags ---

    /** The complex task it is part of, what it carries on from and what carries on from it, and its subtasks. */
    public com.superagent.api.task.TaskRelationsDto relations(String id, String owner) {
        Task task = requireVisible(id, owner);
        Views v = views();
        com.superagent.core.task.TaskLink link = v.link(id);
        java.util.function.Function<String, TaskDto> dto = other -> other == null ? null
                : tasks.findTask(other).filter(t -> t.status() != TaskStatus.DELETED).map(t -> toListDto(t, v)).orElse(null);
        List<TaskDto> followUps = links == null ? List.of()
                : links.followUps(id).stream().map(dto).filter(java.util.Objects::nonNull).toList();
        List<TaskDto> subtasks = v.kids(id).stream().map(t -> toListDto(t, v)).toList();
        return new com.superagent.api.task.TaskRelationsDto(dto.apply(link == null ? null : link.parentId()),
                dto.apply(link == null ? null : link.continuesFrom()), followUps, subtasks, v.totalSpend(task));
    }

    /** What a subtask of {@code parentId} came up with, in full (or why it failed). */
    public String subtaskOutput(String parentId, String childId, String owner) {
        requireVisible(parentId, owner);
        Task child = children(parentId).stream().filter(k -> k.id().equals(childId)).findFirst()
                .orElseThrow(() -> new TaskNotFoundException(childId));
        String out = lastAnswer(childId);
        if (out != null) {
            return out;
        }
        return child.status() == TaskStatus.ERROR ? "失败：" + child.error() : "（还没有结果，状态 " + child.status() + "）";
    }

    /** Replaces the task's topic tags (trimmed, deduplicated, at most {@value #MAX_TAGS}). */
    public TaskDto setTags(String id, String owner, List<String> given) {
        Task task = require(id, owner);
        if (tagStore == null) {
            throw new IllegalStateException("tags need a tag store");
        }
        tagStore.set(id, cleanTags(given));
        return toDto(task);
    }

    static final int MAX_TAGS = 8;

    static List<String> cleanTags(List<String> given) {
        java.util.LinkedHashSet<String> out = new java.util.LinkedHashSet<>();
        for (String t : given == null ? List.<String>of() : given) {
            String c = t == null ? "" : t.strip().replaceAll("[\\s#]+", " ").strip();
            if (!c.isEmpty() && c.length() <= 20 && out.size() < MAX_TAGS) {
                out.add(c);
            }
        }
        return List.copyOf(out);
    }

    /** What a list view needs about many tasks at once, read once per request. */
    private Views views() {
        Map<String, com.superagent.core.task.TaskLink> byTask = new HashMap<>();
        Map<String, List<Task>> kids = new HashMap<>();
        if (links != null) {
            List<com.superagent.core.task.TaskLink> all = links.all();
            all.forEach(l -> byTask.put(l.taskId(), l));
            if (all.stream().anyMatch(l -> l.parentId() != null)) {
                Map<String, Task> byId = new HashMap<>();
                tasks.listTasks().forEach(t -> byId.put(t.id(), t));
                all.stream().filter(l -> l.parentId() != null).sorted(Comparator.comparing(com.superagent.core.task.TaskLink::createdAt))
                        .forEach(l -> {
                            Task k = byId.get(l.taskId());
                            if (k != null && k.status() != TaskStatus.DELETED) {
                                kids.computeIfAbsent(l.parentId(), p -> new ArrayList<>()).add(k);
                            }
                        });
            }
        }
        return new Views(byTask, kids, tagStore == null ? Map.of() : tagStore.all(), tasks.numbers());
    }

    /** As {@link #views()}, for one task only (a detail page polling its status). */
    private Views viewsOf(Task t) {
        Map<String, com.superagent.core.task.TaskLink> byTask = new HashMap<>();
        Map<String, List<Task>> kids = new HashMap<>();
        if (links != null) {
            links.find(t.id()).ifPresent(l -> byTask.put(t.id(), l));
            if (splits(t)) {
                kids.put(t.id(), children(t.id()));
            }
        }
        return new Views(byTask, kids, tagStore == null ? Map.of() : Map.of(t.id(), tagStore.tags(t.id())), tasks.numbers());
    }

    private final class Views {
        private final Map<String, com.superagent.core.task.TaskLink> links;
        private final Map<String, List<Task>> kids;
        private final Map<String, List<String>> tags;
        private final Map<String, java.util.Optional<String>> agents = new HashMap<>();
        private final Map<String, String> names = new HashMap<>();
        private final Map<String, Long> numbers;

        Views(Map<String, com.superagent.core.task.TaskLink> links, Map<String, List<Task>> kids, Map<String, List<String>> tags,
              Map<String, Long> numbers) {
            this.links = links;
            this.kids = kids;
            this.tags = tags;
            this.numbers = numbers;
        }

        Long number(String id) {
            return numbers.get(id);
        }

        com.superagent.core.task.TaskLink link(String id) {
            return links.get(id);
        }

        private Map<String, List<com.superagent.core.task.TaskDependency>> waits;

        List<com.superagent.core.task.TaskDependency> dependencies(String id) {
            if (waits == null) {
                waits = dependencies == null ? Map.of() : dependencies.byTask();
            }
            return waits.getOrDefault(id, List.of());
        }

        boolean isChild(String id) {
            com.superagent.core.task.TaskLink l = links.get(id);
            return l != null && l.parentId() != null;
        }

        List<Task> kids(String id) {
            return kids.getOrDefault(id, List.of());
        }

        List<String> tags(String id) {
            return tags.getOrDefault(id, List.of());
        }

        String agentOf(String id) {
            return taskAgents == null ? null
                    : agents.computeIfAbsent(id, k -> taskAgents.agentOf(k)).orElse(null);
        }

        String agentName(String agentId) {
            return names.computeIfAbsent(agentId, a -> doers == null ? a : doers.name(a).orElse(a));
        }

        BigDecimal totalSpend(Task t) {
            BigDecimal sum = t.spend() == null ? BigDecimal.ZERO : t.spend();
            for (Task k : kids(t.id())) {
                sum = sum.add(k.spend() == null ? BigDecimal.ZERO : k.spend());
            }
            return sum;
        }
    }

    private String sessionState(String taskId, String sessionId) {
        if (sessionId == null) {
            return null;
        }
        synchronized (schedulerLock) {
            TaskSessionPool.Session s = pool.findSession(sessionId);
            if (s == null) {
                return "released";
            }
            if (!taskId.equals(s.taskId)) {
                return s.state == TaskSessionPool.State.IDLE ? "idle" : "in_use";
            }
            return s.state == TaskSessionPool.State.RESERVED ? "reserved" : "busy";
        }
    }

    private MessageDto toMessageDto(String taskId, ChatMessage m) {
        List<String> urls = m.role() == MessageRole.USER
                ? images.urls(ApiPaths.TASKS + "/" + taskId + "/messages", taskId, m.id()) : List.of();
        return new MessageDto(m.id(), m.role().name().toLowerCase(), m.content(), m.createdAt(), urls);
    }

    private static TaskEventDto toEventDto(AgentEvent e) {
        return new TaskEventDto(e.type().name().toLowerCase(), e.seq(), e.payload(), e.createdAt());
    }

    /**
     * Employee handover: stop actively running tasks owned by {@code fromUserId}, then reassign
     * {@code createdBy} to {@code toUserId}. {@link TaskStatus#PENDING} / {@link TaskStatus#WAITING}
     * keep their status; any in-memory queue entries move to the successor so {@link #tryDispatch}
     * can continue them (tryDispatch alone never reloads PENDING rows from the store).
     */
    public TaskHandoverResult transferOwnership(String fromUserId, String toUserId) {
        if (fromUserId == null || toUserId == null || fromUserId.equals(toUserId)) {
            return new TaskHandoverResult(0, 0);
        }
        List<Task> mine = owned(fromUserId).toList();
        java.util.Set<String> ids = mine.stream().map(Task::id).collect(java.util.stream.Collectors.toSet());
        List<QueuedRun> moved = new ArrayList<>();
        synchronized (schedulerLock) {
            Deque<QueuedRun> q = queues.get(fromUserId);
            if (q != null) {
                for (java.util.Iterator<QueuedRun> it = q.iterator(); it.hasNext(); ) {
                    QueuedRun run = it.next();
                    if (ids.contains(run.taskId())) {
                        moved.add(run);
                        it.remove();
                    }
                }
            }
        }
        int stopped = 0;
        int reassigned = 0;
        for (Task task : mine) {
            Task current = task;
            // Issue #22: only RUNNING / NEEDS_CONFIRMATION are stop-then-reassign.
            // PENDING / WAITING keep their status and only change createdBy.
            if (current.status() == TaskStatus.RUNNING || current.status() == TaskStatus.NEEDS_CONFIRMATION) {
                try {
                    stop(current.id(), fromUserId);
                } catch (RuntimeException e) {
                    log.warn("handover stop task {} failed: {}", current.id(), e.getMessage());
                }
                current = tasks.findTask(current.id()).orElse(current);
                if (current.status() == TaskStatus.RUNNING || current.status() == TaskStatus.NEEDS_CONFIRMATION) {
                    current = current.finished(TaskStatus.STOPPED, current.progress(), "因离职交接停止");
                    tasks.save(current);
                    publish(current, null);
                }
                stopped++;
            }
            current = tasks.findTask(current.id()).orElse(current);
            if (current.status() != TaskStatus.DELETED && !toUserId.equals(current.createdBy())) {
                tasks.save(current.withCreatedBy(toUserId));
                reassigned++;
            }
        }
        java.util.Set<String> movedIds = moved.stream().map(QueuedRun::taskId)
                .collect(java.util.stream.Collectors.toSet());
        synchronized (schedulerLock) {
            Deque<QueuedRun> dest = queues.computeIfAbsent(toUserId, k -> new ArrayDeque<>());
            java.util.Set<String> already = dest.stream().map(QueuedRun::taskId)
                    .collect(java.util.stream.Collectors.toCollection(java.util.HashSet::new));
            for (QueuedRun run : moved) {
                Task t = tasks.findTask(run.taskId()).orElse(null);
                if (t == null || t.status() != TaskStatus.PENDING || !already.add(run.taskId())) {
                    continue;
                }
                dest.addLast(run);
            }
            // Admitted but not in any queue (e.g. race) would never start again — drop the mark
            // so the scheduler / admit path can pick never-started PENDING work back up.
            for (String id : ids) {
                if (movedIds.contains(id)) {
                    continue;
                }
                Task t = tasks.findTask(id).orElse(null);
                if (t != null && t.status() == TaskStatus.PENDING && t.workspaceDir() == null) {
                    admitted.remove(id);
                }
            }
        }
        tryDispatch(toUserId);
        Runnable wake = wakeScheduler;
        if (wake != null) {
            wake.run();
        }
        log.info("handover tasks from {} to {}: stopped={}, reassigned={}, requeued={}",
                fromUserId, toUserId, stopped, reassigned, movedIds.size());
        return new TaskHandoverResult(stopped, reassigned);
    }

    public record TaskHandoverResult(int stopped, int reassigned) {
    }

    @PreDestroy
    void shutdown() {
        executor.shutdownNow();
    }
}
