package com.superagent.task;

import com.superagent.api.task.CreateTaskRequest;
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
import com.superagent.core.task.Task;
import com.superagent.core.task.TaskPhaseStore;
import com.superagent.core.task.TaskRunState;
import com.superagent.core.task.TaskRunStateStore;
import com.superagent.core.task.TaskStatus;
import com.superagent.core.task.TaskStore;
import com.superagent.core.tenant.TenantContext;
import com.superagent.runtime.attachment.ImageAttachmentStore;
import com.superagent.runtime.cli.CliProcesses;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/** A server shutdown lets running turns finish, cuts short the rest without wasting retries, and the next start resumes them. */
// Ends every tracked CLI process in this JVM: nothing else may run alongside it.
@Isolated
class TaskShutdownTest {

    private static final ImageAttachmentStore IMAGES =
            new ImageAttachmentStore(System.getProperty("java.io.tmpdir") + "/sa-test-images-" + UUID.randomUUID());

    private final Stores stores = new Stores();
    private final String root = System.getProperty("java.io.tmpdir") + "/sa-shutdown-" + UUID.randomUUID();

    @BeforeEach
    void inCompany() {
        TenantContext.set("acme");
    }

    @AfterEach
    void leaveCompany() {
        TenantContext.clear();
    }

    @Test
    void shutdownWaitsForTheRunningTurnToFinish() {
        TaskService service = service(new ScriptedRunner(sink -> sleep(600)));
        String id = startAndAwaitRunning(service);

        long start = System.nanoTime();
        new TaskShutdown(service, null, Duration.ofSeconds(10), List.of()).stop();

        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(5));
        assertThat(stores.tasks.findTask(id).orElseThrow().status()).isEqualTo(TaskStatus.DONE);
        assertThat(stores.runStates.find(id).map(TaskRunState::interruptedByRestart)).isNotEqualTo(Optional.of(true));
    }

    @Test
    void aTurnStillRunningAtTheTimeoutIsCutShortAndResumedAtOnceAfterTheRestart() throws Exception {
        List<Process> started = Collections.synchronizedList(new ArrayList<>());
        List<String> sessions = Collections.synchronizedList(new ArrayList<>());
        TaskService service = service(new ScriptedRunner((req, c) -> {
            sessions.add(req.sessionId());
            Process p = CliProcesses.track(new ProcessBuilder("sh", "-c", "sleep 60 & wait").start());
            started.add(p);
            c.onCancel(p::destroyForcibly);
            p.waitFor();
        }));
        String id = startAndAwaitRunning(service);
        await().atMost(Duration.ofSeconds(5)).until(() -> !started.isEmpty() && started.get(0).descendants().findAny().isPresent());
        List<ProcessHandle> children = started.get(0).descendants().toList();
        int attempts = attempts(id);

        new TaskShutdown(service, null, Duration.ofSeconds(1), List.of()).stop();

        assertThat(started.get(0).isAlive()).isFalse();
        for (ProcessHandle child : children) {
            child.onExit().get(5, TimeUnit.SECONDS);
        }
        Task cut = stores.tasks.findTask(id).orElseThrow();
        assertThat(cut.status()).isEqualTo(TaskStatus.RUNNING); // not STOPPED, not ERROR: the restart picks it up
        TaskRunState interrupted = stores.runStates.find(id).orElseThrow();
        assertThat(interrupted.interruptedByRestart()).isTrue();
        assertThat(stores.runStore.listEvents(id)).anySatisfy(e -> {
            assertThat(e.type()).isEqualTo(AgentEventType.SYSTEM);
            assertThat(e.payload()).contains("服务重启");
        });

        // The next process: what the watchdog does for every RUNNING task on start.
        List<AgentRunRequest> resumed = Collections.synchronizedList(new ArrayList<>());
        TaskService restarted = service(new ScriptedRunner((req, c) -> resumed.add(req)));
        restarted.restoreSessions();
        restarted.recover(id);

        await().atMost(Duration.ofSeconds(5)).until(() -> stores.tasks.findTask(id).orElseThrow().status() == TaskStatus.DONE);
        assertThat(resumed).singleElement().satisfies(r -> assertThat(r.agentSessionId()).isEqualTo(sessions.get(0))); // --resume
        TaskRunState after = stores.runStates.find(id).orElseThrow();
        assertThat(after.attemptCount()).isEqualTo(attempts);
        assertThat(after.failureCount()).isZero();
        assertThat(after.interruptedByRestart()).isFalse();
    }

    @Test
    void afterShutdownTheSchedulerLetsNoNewTaskIn() {
        List<String> ran = Collections.synchronizedList(new ArrayList<>());
        TaskService service = service(new ScriptedRunner((req, c) -> ran.add(req.sessionId())));
        com.superagent.core.tenant.Company acme = new com.superagent.core.tenant.Company("acme", "Acme", true, null, null, null,
                null, Instant.now(), Instant.now());
        com.superagent.platform.tenant.CompanyService companies = new com.superagent.platform.tenant.CompanyService(
                new com.superagent.core.tenant.CompanyStore() {
                    @Override public List<com.superagent.core.tenant.Company> list() { return List.of(acme); }
                    @Override public Optional<com.superagent.core.tenant.Company> find(String id) { return Optional.of(acme); }
                    @Override public com.superagent.core.tenant.Company save(com.superagent.core.tenant.Company c) { return c; }
                }, e -> { });
        TaskScheduler scheduler = new TaskScheduler(companies, service, 1);
        scheduler.start();
        String before = service.create(brief()).id();
        await().atMost(Duration.ofSeconds(5)).until(() -> stores.tasks.findTask(before).orElseThrow().status() == TaskStatus.DONE);

        new TaskShutdown(service, scheduler, Duration.ofSeconds(5), List.of()).stop();
        String after = service.create(brief()).id();

        await().during(Duration.ofSeconds(2)).atMost(Duration.ofSeconds(3))
                .until(() -> stores.tasks.findTask(after).orElseThrow().status() == TaskStatus.PENDING);
        assertThat(ran).hasSize(1);
    }

    /** Every Worker reconnects after the restart: the task waits for its own rather than failing before it's back. */
    @Test
    void afterARestartATaskWaitsForItsWorkerToReconnect() {
        TaskService service = service(new ScriptedRunner((req, c) -> { }));
        service.beginShutdown();
        String id = service.create(brief()).id();
        await().atMost(Duration.ofSeconds(5)).until(() -> stores.runStates.find(id).map(TaskRunState::interruptedByRestart).orElse(false));
        stores.tasks.save(stores.tasks.findTask(id).orElseThrow().withWorkspaceDir("worker:w1:/data/workspaces/acme/tasks/" + id));

        java.util.concurrent.atomic.AtomicBoolean connected = new java.util.concurrent.atomic.AtomicBoolean();
        com.superagent.worker.hub.WorkspacePlacement placement = org.mockito.Mockito.mock(com.superagent.worker.hub.WorkspacePlacement.class);
        org.mockito.Mockito.when(placement.usable(org.mockito.ArgumentMatchers.anyString())).thenAnswer(a -> connected.get());
        List<AgentRunRequest> resumed = Collections.synchronizedList(new ArrayList<>());
        TaskService restarted = service(new ScriptedRunner((req, c) -> resumed.add(req)));
        restarted.setPlacement(placement);
        restarted.setWorkerReconnect(Duration.ofSeconds(30));
        restarted.restoreSessions();
        restarted.recover(id);

        await().during(Duration.ofMillis(700)).atMost(Duration.ofSeconds(2)).until(resumed::isEmpty);
        connected.set(true);
        await().atMost(Duration.ofSeconds(5)).until(() -> stores.tasks.findTask(id).orElseThrow().status() == TaskStatus.DONE);
        assertThat(resumed).hasSize(1);
        assertThat(stores.runStates.find(id).orElseThrow().failureCount()).isZero();
    }

    /** After a crash nothing marked the task: still, right after the start, it waits for its Worker to reconnect. */
    @Test
    void afterACrashATaskAlsoWaitsForItsWorkerToReconnect() {
        java.util.concurrent.CountDownLatch crashed = new java.util.concurrent.CountDownLatch(1);
        TaskService service = service(new ScriptedRunner((req, c) -> {
            try {
                crashed.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }));
        String id = service.create(brief()).id();
        await().atMost(Duration.ofSeconds(5)).until(() -> stores.tasks.findTask(id).orElseThrow().status() == TaskStatus.RUNNING);
        stores.tasks.save(stores.tasks.findTask(id).orElseThrow().withWorkspaceDir("worker:w1:/data/workspaces/acme/tasks/" + id));

        java.util.concurrent.atomic.AtomicBoolean connected = new java.util.concurrent.atomic.AtomicBoolean();
        com.superagent.worker.hub.WorkspacePlacement placement = org.mockito.Mockito.mock(com.superagent.worker.hub.WorkspacePlacement.class);
        org.mockito.Mockito.when(placement.usable(org.mockito.ArgumentMatchers.anyString())).thenAnswer(a -> connected.get());
        List<AgentRunRequest> resumed = Collections.synchronizedList(new ArrayList<>());
        TaskService restarted = service(new ScriptedRunner((req, c) -> resumed.add(req)));
        restarted.setPlacement(placement);
        restarted.setWorkerReconnect(Duration.ofSeconds(30));
        restarted.restoreSessions();
        try {
            restarted.recover(id);
            await().during(Duration.ofMillis(700)).atMost(Duration.ofSeconds(2)).until(resumed::isEmpty);
            connected.set(true);
            await().atMost(Duration.ofSeconds(5)).until(() -> stores.tasks.findTask(id).orElseThrow().status() == TaskStatus.DONE);
            assertThat(resumed).hasSize(1);
            assertThat(stores.runStates.find(id).orElseThrow().failureCount()).isZero();
        } finally {
            crashed.countDown();
        }
    }

    /** v0.4 §5: its Worker doesn't come back: the task carries on in a new workspace on another, in a new conversation. */
    @Test
    void aTaskWhoseWorkerNeverComesBackCarriesOnElsewhereInANewConversation() {
        TaskService service = service(new ScriptedRunner((req, c) -> { }));
        service.beginShutdown();
        String id = service.create(brief()).id();
        await().atMost(Duration.ofSeconds(5)).until(() -> stores.runStates.find(id).map(TaskRunState::interruptedByRestart).orElse(false));
        stores.tasks.save(stores.tasks.findTask(id).orElseThrow().withWorkspaceDir("worker:gone:/data/workspaces/acme/tasks/" + id));

        String elsewhere = "worker:w2:/data/workspaces/acme/tester/tasks/" + UUID.randomUUID();
        com.superagent.worker.hub.WorkspacePlacement placement = org.mockito.Mockito.mock(com.superagent.worker.hub.WorkspacePlacement.class);
        org.mockito.Mockito.when(placement.usable(org.mockito.ArgumentMatchers.anyString())).thenAnswer(a -> !((String) a.getArgument(0)).startsWith("worker:gone:"));
        org.mockito.Mockito.when(placement.fits(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any())).thenReturn(true);
        org.mockito.Mockito.when(placement.place(org.mockito.ArgumentMatchers.eq("tasks"), org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any())).thenReturn(elsewhere);
        List<AgentRunRequest> resumed = Collections.synchronizedList(new ArrayList<>());
        TaskService restarted = service(new ScriptedRunner((req, c) -> resumed.add(req)));
        restarted.setPlacement(placement);
        restarted.setWorkerReconnect(Duration.ofMillis(300));
        restarted.restoreSessions();
        // The Workers' files, in a test: nothing to make there (this class runs alone, so it may swap them).
        com.superagent.runtime.workspace.Workspaces.use(org.mockito.Mockito.mock(com.superagent.core.workspace.WorkspaceFiles.class));
        try {
            restarted.recover(id);
            await().atMost(Duration.ofSeconds(5)).until(() -> stores.tasks.findTask(id).orElseThrow().status() == TaskStatus.DONE);
        } finally {
            com.superagent.runtime.workspace.Workspaces.use(com.superagent.runtime.workspace.Workspaces.local());
        }
        assertThat(stores.tasks.findTask(id).orElseThrow().workspaceDir()).isEqualTo(elsewhere);
        assertThat(resumed).singleElement().satisfies(r -> {
            assertThat(r.workspaceDir()).isEqualTo(elsewhere);
            assertThat(r.isFirstTurn()).as("nothing to resume there").isTrue();
            assertThat(r.prompt()).contains("换了一台", "Do the thing.");
        });
        assertThat(stores.runStore.listEvents(id)).anySatisfy(e -> assertThat(e.payload()).contains("原来的执行机器不在了"));
    }

    /**
     * v0.4 §5: a run that failed because its Worker went away failed for the machine, not the model: the retry goes on
     * another Worker on the same model, not one up.
     */
    @Test
    void aRunLostWithItsWorkerIsRetriedElsewhereOnTheSameModel() {
        java.util.concurrent.atomic.AtomicBoolean gone = new java.util.concurrent.atomic.AtomicBoolean();
        String first = "worker:w1:/data/workspaces/acme/tester/tasks/" + UUID.randomUUID();
        String elsewhere = "worker:w2:/data/workspaces/acme/tester/tasks/" + UUID.randomUUID();
        com.superagent.worker.hub.WorkspacePlacement placement = org.mockito.Mockito.mock(com.superagent.worker.hub.WorkspacePlacement.class);
        org.mockito.Mockito.when(placement.usable(org.mockito.ArgumentMatchers.anyString()))
                .thenAnswer(a -> !(gone.get() && ((String) a.getArgument(0)).startsWith("worker:w1:")));
        org.mockito.Mockito.when(placement.fits(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any())).thenReturn(true);
        org.mockito.Mockito.when(placement.place(org.mockito.ArgumentMatchers.eq("tasks"), org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any())).thenAnswer(a -> gone.get() ? elsewhere : first);
        List<AgentRunRequest> runs = Collections.synchronizedList(new ArrayList<>());
        AgentRunner runner = new AgentRunner() {
            @Override public AgentType type() { return AgentType.CLAUDE; }
            @Override public void run(AgentRunRequest req, AgentEventSink sink, Cancellation c) {
                runs.add(req);
                boolean lost = runs.size() == 1;
                if (lost) {
                    gone.set(true); // its Worker went away mid-run
                }
                sink.emit(new AgentEvent(req.sessionId(), null, 0, lost ? AgentEventType.ERROR : AgentEventType.RESULT,
                        lost ? "claude exited with code -1" : "done", Instant.now()));
            }
        };
        List<com.superagent.core.task.TaskModelChoice> kept = Collections.synchronizedList(new ArrayList<>());
        TaskService service = service(runner);
        service.setPlacement(placement);
        service.setModelSelection(new com.superagent.core.task.TaskModelSelector() {
            @Override public boolean enabled() { return true; }
            @Override public Optional<com.superagent.core.task.TaskModelChoice> choose(Task t) {
                return Optional.of(new com.superagent.core.task.TaskModelChoice(t.id(), 0, "judge", "easy", "fast", "cheap",
                        "claude", "judge-model", "- cheap\n- strong", "easy one", Instant.now()));
            }
            @Override public Optional<com.superagent.core.task.TaskModelChoice> escalate(Task t, String failure) {
                return Optional.of(new com.superagent.core.task.TaskModelChoice(t.id(), 0, "escalation", null, "strong",
                        "strong", "claude", null, null, failure, Instant.now()));
            }
        }, new com.superagent.core.task.TaskModelChoiceStore() {
            @Override public void save(com.superagent.core.task.TaskModelChoice c) { kept.add(c); }
            @Override public List<com.superagent.core.task.TaskModelChoice> list(String id) {
                return kept.stream().filter(c -> c.taskId().equals(id)).toList();
            }
        });
        com.superagent.runtime.workspace.Workspaces.use(org.mockito.Mockito.mock(com.superagent.core.workspace.WorkspaceFiles.class));
        try {
            String id = service.create(brief()).id();
            // Choosing its model first: slow to start under a full parallel build.
            await().atMost(Duration.ofSeconds(30)).until(() -> stores.tasks.findTask(id).orElseThrow().status() == TaskStatus.ERROR
                    && !service.activeTaskIds().contains(id)); // its run has let go: the retry may start
            assertThat(stores.tasks.findTask(id).orElseThrow().model()).as("not moved up a tier").isEqualTo("cheap");

            service.recover(id); // the watchdog's retry
            await().atMost(Duration.ofSeconds(30)).until(() -> stores.tasks.findTask(id).orElseThrow().status() == TaskStatus.DONE);
            assertThat(runs).extracting(AgentRunRequest::model).containsExactly("cheap", "cheap");
            assertThat(runs.get(1).workspaceDir()).isEqualTo(elsewhere);
            assertThat(runs.get(1).prompt()).contains("换了一台");
            assertThat(kept).noneMatch(c -> c.by().equals("escalation"));
            assertThat(stores.runStore.listEvents(id)).anySatisfy(e -> assertThat(e.payload()).contains("模型不变"));
        } finally {
            com.superagent.runtime.workspace.Workspaces.use(com.superagent.runtime.workspace.Workspaces.local());
        }
    }

    @Test
    void aFirstTurnThatNeverStartedBeforeTheShutdownStartsItsConversationAfterTheRestart() {
        TaskService service = service(new ScriptedRunner((req, c) -> { }));
        service.beginShutdown(); // a queued task let in as a slot freed up during the shutdown
        String id = service.create(brief()).id();
        await().atMost(Duration.ofSeconds(5)).until(() -> stores.runStates.find(id).map(TaskRunState::interruptedByRestart).orElse(false));

        List<AgentRunRequest> resumed = Collections.synchronizedList(new ArrayList<>());
        TaskService restarted = service(new ScriptedRunner((req, c) -> resumed.add(req)));
        restarted.restoreSessions();
        restarted.recover(id);

        await().atMost(Duration.ofSeconds(5)).until(() -> stores.tasks.findTask(id).orElseThrow().status() == TaskStatus.DONE);
        assertThat(resumed).singleElement().satisfies(r -> assertThat(r.isFirstTurn()).isTrue()); // no --resume of a conversation that never was
        assertThat(stores.runStates.find(id).orElseThrow().attemptCount()).isEqualTo(1);
    }

    @Test
    void aRunningTaskNotMarkedAsInterruptedStillCountsAsARetry() {
        TaskService service = service(new ScriptedRunner(sink -> { }));
        String id = service.create(brief()).id();
        await().atMost(Duration.ofSeconds(5)).until(() -> stores.tasks.findTask(id).orElseThrow().status() == TaskStatus.DONE);
        stores.tasks.save(stores.tasks.findTask(id).orElseThrow().withStatus(TaskStatus.RUNNING)); // a crash, not a shutdown
        int attempts = attempts(id);

        service.recover(id);

        await().atMost(Duration.ofSeconds(5)).until(() -> stores.tasks.findTask(id).orElseThrow().status() == TaskStatus.DONE);
        assertThat(stores.runStates.find(id).orElseThrow().attemptCount()).isEqualTo(attempts + 1);
    }

    /** No stored row yet is the first attempt. */
    private int attempts(String id) {
        return stores.runStates.find(id).map(TaskRunState::attemptCount).orElse(1);
    }

    private String startAndAwaitRunning(TaskService service) {
        String id = service.create(brief()).id();
        await().atMost(Duration.ofSeconds(5)).until(() -> service.activeTaskIds().contains(id));
        return id;
    }

    private TaskService service(AgentRunner runner) {
        return new TaskService(stores.tasks, stores.phases, stores.runStates, stores.runStore, List.of(runner), IMAGES,
                root, "", "", false, 5, "tester", null, null, null, null, null);
    }

    /**
     * v0.4 §7: a task set to run on its owner's computer while that is offline waits (saying so once, retried on every
     * pass), and once it has waited as long as they wait, runs in the cloud. One on a repository on their computer
     * never moves.
     */
    @Test
    void aTaskWaitsForItsOwnersComputerThenRunsInTheCloud() {
        java.util.concurrent.atomic.AtomicReference<String> runOn = new java.util.concurrent.atomic.AtomicReference<>("my_computer");
        String cloud = "worker:w2:/data/workspaces/acme/tester/tasks/" + UUID.randomUUID();
        com.superagent.worker.hub.WorkspacePlacement placement = org.mockito.Mockito.mock(com.superagent.worker.hub.WorkspacePlacement.class);
        org.mockito.Mockito.when(placement.usable(org.mockito.ArgumentMatchers.anyString())).thenReturn(true);
        org.mockito.Mockito.when(placement.fits(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any())).thenReturn(true);
        org.mockito.Mockito.when(placement.place(org.mockito.ArgumentMatchers.eq("tasks"), org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any())).thenAnswer(a -> {
                    if ("my_computer".equals(a.getArgument(4))) {
                        throw new com.superagent.worker.hub.MyComputerOfflineException("你的电脑不在线");
                    }
                    return cloud;
                });
        com.superagent.worker.hub.RunLocations locations = org.mockito.Mockito.mock(com.superagent.worker.hub.RunLocations.class);
        org.mockito.Mockito.when(locations.forTask(org.mockito.ArgumentMatchers.anyString())).thenAnswer(a -> runOn.get());
        org.mockito.Mockito.when(locations.offlineWait(org.mockito.ArgumentMatchers.any())).thenReturn(Duration.ofMillis(300));
        org.mockito.Mockito.doAnswer(a -> { runOn.set("cloud"); return null; }).when(locations)
                .moveTaskToCloud(org.mockito.ArgumentMatchers.anyString());
        TaskService service = service(new ScriptedRunner((req, c) -> { }));
        service.setPlacement(placement);
        service.setRunLocations(locations);
        com.superagent.runtime.workspace.Workspaces.use(org.mockito.Mockito.mock(com.superagent.core.workspace.WorkspaceFiles.class));
        try {
            String id = service.create(brief()).id();
            Task waiting = stores.tasks.findTask(id).orElseThrow();
            assertThat(waiting.status()).isEqualTo(TaskStatus.PENDING);
            assertThat(stores.runStore.listEvents(id)).anySatisfy(e -> assertThat(e.payload()).contains("你的电脑不在线", "电脑上线后自动开始"));
            service.admit(waiting); // the next pass, still offline: said once only
            assertThat(stores.runStore.listEvents(id).stream().filter(e -> e.payload().contains("你的电脑不在线"))).hasSize(1);

            sleep(400);
            service.admit(waiting); // waited long enough: the cloud
            assertThat(runOn.get()).isEqualTo("cloud");
            assertThat(stores.runStore.listEvents(id)).anySatisfy(e -> assertThat(e.payload()).contains("改到云端跑"));
            service.admit(waiting);
            await().atMost(Duration.ofSeconds(10)).until(() -> stores.tasks.findTask(id).orElseThrow().status() == TaskStatus.DONE);
            assertThat(stores.tasks.findTask(id).orElseThrow().workspaceDir()).isEqualTo(cloud);
        } finally {
            com.superagent.runtime.workspace.Workspaces.use(com.superagent.runtime.workspace.Workspaces.local());
        }
        assertThat(TaskService.onTheirOwnRepository(new Task("t", "T", null, null, "/home/ada/shop", null, null, TaskStatus.PENDING,
                0, java.math.BigDecimal.ZERO, null, AgentType.CLAUDE, null, "ada", null, Instant.now(), null, null, Instant.now())))
                .as("a path on their computer: stays").isTrue();
        assertThat(TaskService.onTheirOwnRepository(new Task("t", "T", null, null, "https://git.example.com/shop.git", null, null,
                TaskStatus.PENDING, 0, java.math.BigDecimal.ZERO, null, AgentType.CLAUDE, null, "ada", null, Instant.now(), null,
                null, Instant.now()))).isFalse();
    }

    /**
     * v0.4 §11: at shutdown a turn running on a Worker is left running there (not waited for, not ended, no retry
     * spent); the next start takes that same process back under the same message, and what it said before isn't kept
     * twice. A kept turn whose process is no longer held is ended there and runs again as a new one.
     */
    @Test
    void aTurnOnAWorkerIsLeftRunningAtShutdownAndTakenBackAfterTheRestart() throws Exception {
        String dir = "worker:w1:/data/workspaces/acme/tester/tasks/" + UUID.randomUUID();
        com.superagent.worker.hub.WorkspacePlacement placement = org.mockito.Mockito.mock(com.superagent.worker.hub.WorkspacePlacement.class);
        org.mockito.Mockito.when(placement.usable(org.mockito.ArgumentMatchers.anyString())).thenReturn(true);
        org.mockito.Mockito.when(placement.fits(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any())).thenReturn(true);
        org.mockito.Mockito.when(placement.place(org.mockito.ArgumentMatchers.eq("tasks"), org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any())).thenReturn(dir);
        TurnRuns kept = new TurnRuns();
        FakeLauncher worker = new FakeLauncher();
        java.util.concurrent.CountDownLatch letGo = new java.util.concurrent.CountDownLatch(1);
        worker.onRelease = letGo::countDown;
        List<AgentRunRequest> first = Collections.synchronizedList(new ArrayList<>());
        TaskService service = service((req, sink, c) -> {
            first.add(req);
            sink.emit(new AgentEvent(req.sessionId(), null, 1, AgentEventType.TEXT, "before the restart", Instant.now()));
            letGo.await(10, TimeUnit.SECONDS); // its process is let go: the runner here sees it end
            sink.emit(new AgentEvent(req.sessionId(), null, 2, AgentEventType.TEXT, "not kept: it runs on there", Instant.now()));
        });
        service.setPlacement(placement);
        service.setTurnRuns(kept);
        service.setLauncher(worker);
        com.superagent.runtime.workspace.Workspaces.use(org.mockito.Mockito.mock(com.superagent.core.workspace.WorkspaceFiles.class));
        try {
            String id = service.create(brief()).id();
            await().atMost(Duration.ofSeconds(5)).until(() -> !first.isEmpty() && kept.find(id).isPresent());
            String key = kept.find(id).orElseThrow().runKey();
            assertThat(first.get(0).runKey()).isEqualTo(key);
            int attempts = attempts(id);

            long start = System.nanoTime();
            new TaskShutdown(service, null, Duration.ofSeconds(30), List.of()).stop();

            assertThat(Duration.ofNanos(System.nanoTime() - start)).as("not waited for").isLessThan(Duration.ofSeconds(5));
            assertThat(worker.released).containsExactly(key);
            assertThat(stores.tasks.findTask(id).orElseThrow().status()).isEqualTo(TaskStatus.RUNNING);
            assertThat(stores.runStates.find(id).orElseThrow().interruptedByRestart()).isTrue();
            assertThat(kept.find(id)).as("kept for the next start").isPresent();
            String message = kept.find(id).orElseThrow().messageId();

            // The next start: the Worker still holds it. Its output comes again from the start, then on.
            FakeLauncher back = new FakeLauncher();
            back.held.add(key);
            List<AgentRunRequest> second = Collections.synchronizedList(new ArrayList<>());
            TaskService restarted = service((req, sink, c) -> {
                second.add(req);
                sink.emit(new AgentEvent(req.sessionId(), null, 1, AgentEventType.TEXT, "before the restart", Instant.now()));
                sink.emit(new AgentEvent(req.sessionId(), null, 2, AgentEventType.TEXT, "after the restart", Instant.now()));
            });
            restarted.setPlacement(placement);
            restarted.setTurnRuns(kept);
            restarted.setLauncher(back);
            assertThat(restarted.wanted(key)).isTrue();
            assertThat(restarted.wanted("someone-elses")).isFalse();
            restarted.restoreSessions();
            restarted.recover(id);

            await().atMost(Duration.ofSeconds(5)).until(() -> stores.tasks.findTask(id).orElseThrow().status() == TaskStatus.DONE);
            assertThat(second).singleElement().satisfies(r -> assertThat(r.runKey()).isEqualTo(key));
            List<String> said = stores.runStore.listEvents(id).stream()
                    .filter(e -> message.equals(e.messageId()) && e.type() == AgentEventType.TEXT).map(AgentEvent::payload).toList();
            assertThat(said).containsExactly("before the restart", "after the restart");
            assertThat(back.discarded).isEmpty();
            assertThat(kept.find(id)).as("over").isEmpty();
            assertThat(stores.runStates.find(id).orElseThrow().attemptCount()).isEqualTo(attempts);

            // A kept turn whose process the Worker no longer holds: ended there, and the turn runs anew.
            String other = restarted.create(brief()).id();
            await().atMost(Duration.ofSeconds(5)).until(() -> stores.tasks.findTask(other).orElseThrow().status() == TaskStatus.DONE);
            Task done = stores.tasks.findTask(other).orElseThrow();
            stores.tasks.save(done.withStatus(TaskStatus.RUNNING));
            kept.save(new com.superagent.core.task.TaskTurnRun(other, "gone", "gone.1", "w1", null,
                    stores.runStates.find(other).map(TaskRunState::agentSessionId).orElse(null), null, null, Instant.now()));
            List<AgentRunRequest> third = Collections.synchronizedList(new ArrayList<>());
            FakeLauncher none = new FakeLauncher();
            TaskService again = service((req, sink, c) -> third.add(req));
            again.setPlacement(placement);
            again.setTurnRuns(kept);
            again.setLauncher(none);
            again.restoreSessions();
            again.recover(other);
            await().atMost(Duration.ofSeconds(5)).until(() -> !third.isEmpty());
            assertThat(none.discarded).containsExactly("gone.1");
            assertThat(third.get(0).runKey()).isNotEqualTo("gone.1").endsWith(".1");
        } finally {
            letGo.countDown();
            com.superagent.runtime.workspace.Workspaces.use(com.superagent.runtime.workspace.Workspaces.local());
        }
    }

    interface SinkTurn {
        void run(AgentRunRequest req, AgentEventSink sink, Cancellation c) throws Exception;
    }

    private TaskService service(SinkTurn turn) {
        return service(new AgentRunner() {
            @Override
            public AgentType type() {
                return AgentType.CLAUDE;
            }

            @Override
            public void run(AgentRunRequest req, AgentEventSink sink, Cancellation c) {
                try {
                    turn.run(req, sink, c);
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
                sink.emit(new AgentEvent(req.sessionId(), null, 99, AgentEventType.RESULT, "done", Instant.now()));
            }
        });
    }

    /** The Worker side as the task sees it: which runs it holds, which it was told to end or let run on. */
    private static final class FakeLauncher implements com.superagent.core.process.ProcessLauncher {
        final List<String> held = new java.util.concurrent.CopyOnWriteArrayList<>();
        final List<String> discarded = new java.util.concurrent.CopyOnWriteArrayList<>();
        final List<String> released = new java.util.concurrent.CopyOnWriteArrayList<>();
        Runnable onRelease = () -> { };

        @Override
        public com.superagent.core.process.LaunchedProcess launch(com.superagent.core.process.LaunchSpec spec) {
            throw new UnsupportedOperationException();
        }

        @Override
        public boolean holds(String worker, String key) {
            return held.contains(key);
        }

        @Override
        public void discard(String worker, String key) {
            discarded.add(key);
        }

        @Override
        public void release(String worker, String key) {
            released.add(key);
            onRelease.run();
        }
    }

    private static final class TurnRuns implements com.superagent.core.task.TaskTurnRunStore {
        private final Map<String, com.superagent.core.task.TaskTurnRun> rows = new java.util.concurrent.ConcurrentHashMap<>();
        @Override public void save(com.superagent.core.task.TaskTurnRun r) { rows.put(r.taskId(), r); }
        @Override public Optional<com.superagent.core.task.TaskTurnRun> find(String taskId) { return Optional.ofNullable(rows.get(taskId)); }
        @Override public Optional<com.superagent.core.task.TaskTurnRun> findByKey(String key) {
            return rows.values().stream().filter(r -> r.runKey().equals(key)).findFirst();
        }
        @Override public void delete(String taskId) { rows.remove(taskId); }
    }

    private static CreateTaskRequest brief() {
        return new CreateTaskRequest("A", "Do the thing.", null, null, null, null, null, null, "general");
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    interface Turn {
        void run(AgentRunRequest req, Cancellation c) throws Exception;
    }

    /** Runs {@code turn}, then ends the turn with a result unless it was cancelled. */
    private static final class ScriptedRunner implements AgentRunner {
        private final Turn turn;

        ScriptedRunner(Turn turn) {
            this.turn = turn;
        }

        ScriptedRunner(java.util.function.Consumer<AgentEventSink> body) {
            this((req, c) -> body.accept(null));
        }

        @Override
        public AgentType type() {
            return AgentType.CLAUDE;
        }

        @Override
        public void run(AgentRunRequest req, AgentEventSink sink, Cancellation c) {
            try {
                turn.run(req, c);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
            if (!c.isCancelled()) {
                sink.emit(new AgentEvent(req.sessionId(), null, 0, AgentEventType.RESULT, "done", Instant.now()));
            }
        }
    }

    private static final class Stores {
        final TaskStore tasks = new TaskStore() {
            private final Map<String, Task> rows = new LinkedHashMap<>();
            @Override public synchronized List<Task> listTasks() { return new ArrayList<>(rows.values()); }
            @Override public synchronized Optional<Task> findTask(String id) { return Optional.ofNullable(rows.get(id)); }
            @Override public synchronized Task save(Task t) { rows.put(t.id(), t); return t; }
            @Override public synchronized void delete(String id) { rows.remove(id); }
        };
        final TaskPhaseStore phases = new TaskPhaseStore() {
            private final Map<String, String> rows = new LinkedHashMap<>();
            @Override public synchronized Optional<String> findPhasesJson(String taskId) { return Optional.ofNullable(rows.get(taskId)); }
            @Override public synchronized void save(String taskId, String json) { rows.put(taskId, json); }
            @Override public synchronized void delete(String taskId) { rows.remove(taskId); }
        };
        final TaskRunStateStore runStates = new TaskRunStateStore() {
            private final Map<String, TaskRunState> rows = new LinkedHashMap<>();
            @Override public synchronized Optional<TaskRunState> find(String id) { return Optional.ofNullable(rows.get(id)); }
            @Override public synchronized TaskRunState save(TaskRunState s) { rows.put(s.taskId(), s); return s; }
            @Override public synchronized void delete(String id) { rows.remove(id); }
        };
        final ChatStore runStore = new ChatStore() {
            private final Map<String, List<ChatMessage>> messages = new LinkedHashMap<>();
            private final Map<String, List<AgentEvent>> events = new LinkedHashMap<>();
            @Override public ChatSession createSession(ChatSession s) { return s; }
            @Override public Optional<ChatSession> findSession(String id) { return Optional.empty(); }
            @Override public List<ChatSession> listSessions() { return List.of(); }
            @Override public List<ChatSession> listSessionsByAgent(String agentId) { return List.of(); }
            @Override public void updateSession(ChatSession s) { }
            @Override public synchronized ChatMessage appendMessage(ChatMessage m) {
                messages.computeIfAbsent(m.sessionId(), k -> new ArrayList<>()).add(m);
                return m;
            }
            @Override public synchronized List<ChatMessage> listMessages(String id) {
                return new ArrayList<>(messages.getOrDefault(id, List.of()));
            }
            @Override public void updateMessage(String id, String mid, String content) { }
            @Override public synchronized void appendEvent(AgentEvent e) {
                events.computeIfAbsent(e.sessionId(), k -> new ArrayList<>()).add(e);
            }
            @Override public synchronized List<AgentEvent> listEvents(String id) {
                return new ArrayList<>(events.getOrDefault(id, List.of()));
            }
        };
    }
}
