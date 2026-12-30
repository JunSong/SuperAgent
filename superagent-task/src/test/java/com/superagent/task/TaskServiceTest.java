package com.superagent.task;

import com.superagent.api.chat.ImageUploadDto;
import com.superagent.api.task.CreateTaskRequest;
import com.superagent.api.task.TaskDetailDto;
import com.superagent.api.task.TaskCardDto;
import com.superagent.api.task.TaskDto;
import com.superagent.api.task.TaskPageDto;
import com.superagent.core.chat.AgentEvent;
import com.superagent.core.chat.AgentEventSink;
import com.superagent.core.chat.AgentEventType;
import com.superagent.core.chat.AgentRunRequest;
import com.superagent.core.chat.AgentRunner;
import com.superagent.core.chat.AgentType;
import com.superagent.platform.provider.CredentialService;
import com.superagent.core.chat.Cancellation;
import com.superagent.core.chat.ChatMessage;
import com.superagent.core.chat.ChatSession;
import com.superagent.core.chat.ChatStore;
import com.superagent.core.project.ProjectRepo;
import com.superagent.core.task.AssigneeType;
import com.superagent.core.task.HumanTaskState;
import com.superagent.core.task.MergeState;
import com.superagent.core.task.Task;
import com.superagent.core.task.TaskPhaseStore;
import com.superagent.core.task.TaskRunState;
import com.superagent.core.task.TaskRunStateStore;
import com.superagent.core.task.TaskSource;
import com.superagent.core.task.TaskStatus;
import com.superagent.core.task.TaskStore;
import com.superagent.plugin.api.HarnessRun;
import com.superagent.plugin.api.HarnessState;
import com.superagent.plugin.api.TaskHarness;
import com.superagent.plugin.api.TaskParams;
import com.superagent.runtime.attachment.ImageAttachmentStore;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

class TaskServiceTest {

    @org.junit.jupiter.api.BeforeEach
    void inCompany() {
        com.superagent.core.tenant.TenantContext.set("acme"); // work handed to other threads carries the company
    }

    @org.junit.jupiter.api.AfterEach
    void leaveCompany() {
        com.superagent.core.tenant.TenantContext.clear();
    }

    private static final ImageAttachmentStore IMAGES =
            new ImageAttachmentStore(System.getProperty("java.io.tmpdir") + "/sa-test-images-" + UUID.randomUUID());
    /** Just the PNG signature: enough for the store's format sniffing. */
    private static final String PNG = Base64.getEncoder().encodeToString(
            new byte[]{(byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A});

    private static final class InMemoryTaskStore implements TaskStore {
        private final Map<String, Task> rows = new LinkedHashMap<>();
        // Every method locks: the scheduler, the task runs and the test read and write it from different threads.
        @Override public synchronized List<Task> listTasks() { return new ArrayList<>(rows.values()); }
        @Override public synchronized Optional<Task> findTask(String id) { return Optional.ofNullable(rows.get(id)); }
        @Override public synchronized Task save(Task t) { rows.put(t.id(), t); return t; }
        @Override public synchronized void delete(String id) { rows.remove(id); }
    }

    private static final class InMemoryTaskPhaseStore implements TaskPhaseStore {
        private final Map<String, String> rows = new LinkedHashMap<>();
        @Override public synchronized Optional<String> findPhasesJson(String taskId) { return Optional.ofNullable(rows.get(taskId)); }
        @Override public synchronized void save(String taskId, String json) { rows.put(taskId, json); }
        @Override public synchronized void delete(String taskId) { rows.remove(taskId); }
    }

    /** Minimal ChatStore: only the message/event storage tasks use is backed; sessions are unused. */
    private static final class InMemoryRunStore implements ChatStore {
        private final Map<String, List<ChatMessage>> messages = new LinkedHashMap<>();
        private final Map<String, List<AgentEvent>> events = new LinkedHashMap<>();
        @Override public ChatSession createSession(ChatSession s) { return s; }
        @Override public Optional<ChatSession> findSession(String id) { return Optional.empty(); }
        @Override public List<ChatSession> listSessions() { return List.of(); }
        @Override public List<ChatSession> listSessionsByAgent(String agentId) { return List.of(); }
        @Override public void updateSession(ChatSession s) { }
        @Override public synchronized ChatMessage appendMessage(ChatMessage m) {
            messages.computeIfAbsent(m.sessionId(), k -> new ArrayList<>()).add(m); return m;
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
    }

    /** Fake runner that emits a tool-use + text + result; records the session id of each run. */
    private static final class FakeRunner implements AgentRunner {
        private final Supplier<String> turnText;
        private final List<String> sessionIds;
        FakeRunner(Supplier<String> turnText) { this(turnText, null); }
        FakeRunner(Supplier<String> turnText, List<String> sessionIds) { this.turnText = turnText; this.sessionIds = sessionIds; }
        @Override public AgentType type() { return AgentType.CLAUDE; }
        @Override public void run(AgentRunRequest req, AgentEventSink sink, Cancellation c) {
            if (sessionIds != null) { sessionIds.add(req.sessionId()); }
            String out = turnText.get();
            sink.emit(new AgentEvent(req.sessionId(), null, 0, AgentEventType.TOOL_USE, "Edit", Instant.now()));
            sink.emit(new AgentEvent(req.sessionId(), null, 1, AgentEventType.TEXT, out, Instant.now()));
            sink.emit(new AgentEvent(req.sessionId(), null, 2, AgentEventType.RESULT, out, Instant.now()));
        }
    }

    private TaskService service(AgentRunner runner, InMemoryTaskStore tasks) {
        return service(runner, tasks, new InMemoryTaskPhaseStore(), 50);
    }

    private TaskService service(AgentRunner runner, InMemoryTaskStore tasks, int maxParallel) {
        return service(runner, tasks, new InMemoryTaskPhaseStore(), maxParallel);
    }

    private TaskService service(AgentRunner runner, InMemoryTaskStore tasks, InMemoryTaskPhaseStore phases, int maxParallel) {
        TaskService service = new TaskService(tasks, phases, new InMemoryTaskRunStateStore(), new InMemoryRunStore(), List.of(runner), IMAGES,
                System.getProperty("java.io.tmpdir") + "/sa-test-" + UUID.randomUUID(), "", "", false, maxParallel, "tester", null, null, null, null, null);
        service.setSubtaskKinds(List.of(new com.superagent.task.plugin.DemoSplit())); // a plugin kind that splits its work
        return service;
    }

    private static final class InMemoryTaskRunStateStore implements TaskRunStateStore {
        private final Map<String, TaskRunState> rows = new LinkedHashMap<>();
        @Override public synchronized Optional<TaskRunState> find(String id) { return Optional.ofNullable(rows.get(id)); }
        @Override public synchronized TaskRunState save(TaskRunState s) { rows.put(s.taskId(), s); return s; }
        @Override public synchronized void delete(String id) { rows.remove(id); }
    }

    /** A non-coding task, so the generic single-pass flow runs regardless of title wording. */
    private static CreateTaskRequest brief(String title) {
        return new CreateTaskRequest(title, "Do the thing and verify it.", null, "my-repo", "main", null, null, null, "general");
    }

    @Test
    void aPluginsFlowIsChosenByWhatItClaimsCheckedBeforeCreationAndRunsWithItsOwnStateAndSettings() {
        InMemoryTaskStore tasks = new InMemoryTaskStore();
        TaskService service = service(new FakeRunner(() -> "done."), tasks);
        service.setHarnesses(List.of(new com.superagent.task.plugin.DemoFlow()));
        java.util.Map<String, String> saved = new java.util.HashMap<>();
        com.superagent.core.settings.SystemSettingStore store = new com.superagent.core.settings.SystemSettingStore() {
            @Override public java.util.Map<String, String> all() { return saved; }
            @Override public void put(String key, String value) { if (value == null) saved.remove(key); else saved.put(key, value); }
        };
        PluginSettings settings = new PluginSettings(store, List.of(new com.superagent.task.plugin.DemoFlow()));
        service.setPluginSettings(settings);
        store.put("task.demo.rounds", "2"); // kept under the key it had before kinds were plugins
        assertThat(settings.value("demo", "rounds")).isEqualTo("2");
        settings.save("demo", java.util.Map.of("rounds", "3"));
        assertThat(settings.value("demo", "rounds")).isEqualTo("3");
        assertThatThrownBy(() -> settings.save("demo", java.util.Map.of("rounds", "9"))).hasMessageContaining("1 到 5");

        // No kind named: the plugin that claims what was given takes it; one it refuses is never created.
        assertThatThrownBy(() -> service.create(new CreateTaskRequest("x", "做", null, "bad", null, null, null, null, null)))
                .hasMessageContaining("没有这个仓库");
        String id = service.create(new CreateTaskRequest("x", "做", null, "/code/app", null, null, null, null, null)).id();
        assertThat(tasks.findTask(id).orElseThrow().flow()).isEqualTo("demo");
        awaitStatus(tasks, id, "NEEDS_CONFIRMATION");
        TaskDetailDto d = service.detail(id, "tester");
        assertThat(d.harness().extra()).containsEntry("where", "/code/app"); // its own record, through its own view
        assertThat(service.harnessPart(id, "tester", "diff", "a.txt")).isEqualTo("diff of a.txt");

        service.sendMessage(id, "tester", "继续");
        awaitStatus(tasks, id, "DONE");
        assertThat(service.detail(id, "tester").harness().steps()).extracting(com.superagent.api.task.HarnessDto.Step::status)
                .containsExactly("done", "done");
        assertThat(service.lastAnswer(id)).contains("轮数 3");
        assertThat(service.styleGuidePrompt(tasks.findTask(id).orElseThrow())).isNull(); // it said it doesn't write for people
    }

    @Test
    void codingTaskWithoutBriefOrRequirementIsRejectedAtCreation() {
        InMemoryTaskStore tasks = new InMemoryTaskStore();
        TaskService service = service(new FakeRunner(() -> "done."), tasks);
        service.setHarnesses(List.of(new com.superagent.task.plugin.DemoFlow() {
            @Override public String kind() { return "coding"; }
            @Override public boolean codes() { return true; } // a kind whose tasks work on code
        }));
        assertThatThrownBy(() -> service.create(new CreateTaskRequest("只填标题", " ", null,
                "my-repo", "main", null, null, null, "coding")))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("需要说明要做什么");
    }

    private static CreateTaskRequest coding(String title) {
        return new CreateTaskRequest(title, "实现并验收这个前端改动。", null, "my-repo", "main", null, null, null, "coding");
    }

    @Test
    void createRunsToDoneWithOutputAndEvents() {
        InMemoryTaskStore tasks = new InMemoryTaskStore();
        TaskService service = service(new FakeRunner(() -> "交付完成：实现并通过测试。"), tasks);

        String id = service.create(brief("Build widget")).id();

        await().atMost(Duration.ofSeconds(5)).until(() ->
                tasks.findTask(id).map(t -> t.status().name()).orElse("").equals("DONE"));

        Task done = tasks.findTask(id).orElseThrow();
        assertThat(done.progress()).isEqualTo(100);
        assertThat(done.finishedAt()).isNotNull();

        TaskDetailDto detail = service.detail(id, "tester");
        assertThat(detail.events()).isNotEmpty();
        assertThat(detail.messages()).anyMatch(m -> m.role().equals("assistant"));
    }

    @Test
    void legacyNotesWithTheSentinelNumberDoNotStopPolling() {
        InMemoryTaskStore tasks = new InMemoryTaskStore();
        InMemoryRunStore runs = new InMemoryRunStore();
        TaskService service = new TaskService(tasks, new InMemoryTaskPhaseStore(), new InMemoryTaskRunStateStore(), runs,
                List.of(new FakeRunner(() -> "done.")), IMAGES,
                System.getProperty("java.io.tmpdir") + "/sa-test-" + UUID.randomUUID(), "", "", false, 50, "tester",
                null, null, null, null, null);
        String id = service.create(brief("Build widget")).id();
        await().atMost(Duration.ofSeconds(15)).until(() ->
                tasks.findTask(id).map(t -> t.status().name()).orElse("").equals("DONE"));

        // Rows written before notes got a real number: the sentinel is beyond JavaScript's integer range, so the
        // page sends it back imprecisely. The timestamp still moves the cursor past it.
        Instant noteAt = Instant.now().plusSeconds(1);
        runs.appendEvent(new AgentEvent(id, null, Long.MAX_VALUE, AgentEventType.SYSTEM, "old note", noteAt));
        runs.appendEvent(new AgentEvent(id, null, 10, AgentEventType.TEXT, "later", noteAt.plusMillis(1000)));

        var after = service.eventsFrom(id, "tester", noteAt, Long.MAX_VALUE, 200);
        assertThat(after).extracting(com.superagent.api.task.TaskEventDto::seq).containsExactly(10L);
    }

    @Test
    void runLogKeepsTextBlocksNotTokenDeltasAndCutsHugeToolOutput() {
        InMemoryTaskStore tasks = new InMemoryTaskStore();
        String big = "x".repeat(20_000);
        AgentRunner runner = new AgentRunner() {
            @Override public AgentType type() { return AgentType.CLAUDE; }
            @Override public void run(AgentRunRequest req, AgentEventSink sink, Cancellation c) {
                long seq = 0;
                sink.emit(new AgentEvent(req.sessionId(), null, seq++, AgentEventType.THINKING,
                        "considering this and that", Instant.now()));
                for (int i = 0; i < 50; i++) {
                    sink.emit(new AgentEvent(req.sessionId(), null, seq++, AgentEventType.TEXT, "字", Instant.now()));
                }
                // A platform note arrives without a number of its own; it must not end the page's live view.
                sink.emit(new AgentEvent(req.sessionId(), null, Long.MAX_VALUE, AgentEventType.SYSTEM,
                        "── 开发 ──", Instant.now()));
                sink.emit(new AgentEvent(req.sessionId(), null, seq++, AgentEventType.TOOL_USE, "Read", Instant.now()));
                sink.emit(new AgentEvent(req.sessionId(), null, seq++, AgentEventType.TOOL_RESULT, big, Instant.now()));
                sink.emit(new AgentEvent(req.sessionId(), null, seq, AgentEventType.RESULT, "完成", Instant.now()));
            }
        };
        TaskService service = service(runner, tasks);
        String id = service.create(brief("Build widget")).id();
        await().atMost(Duration.ofSeconds(15)).until(() ->
                tasks.findTask(id).map(t -> t.status().name()).orElse("").equals("DONE"));

        var events = service.detail(id, "tester").events();
        // Thinking is not stored; a run of text pieces becomes one block per turn, not fifty rows.
        assertThat(events).noneMatch(e -> "thinking".equals(e.type()));
        // The step note got a real number instead of the sentinel that used to freeze polling.
        assertThat(events).noneMatch(e -> e.seq() == Long.MAX_VALUE);
        assertThat(events).anyMatch(e -> "system".equals(e.type()) && e.payload().contains("开发"));
        var texts = events.stream().filter(e -> "text".equals(e.type())).toList();
        assertThat(texts).isNotEmpty();
        assertThat(texts).allSatisfy(e -> assertThat(e.payload().length()).isGreaterThan(1));
        assertThat(texts.size()).isLessThan(10);
        // A huge tool output is kept as its ends, with how much was left out.
        var results = events.stream().filter(e -> "tool_result".equals(e.type())).toList();
        assertThat(results).isNotEmpty();
        assertThat(results).allSatisfy(e -> {
            assertThat(e.payload()).contains("已省略");
            assertThat(e.payload().length()).isLessThan(big.length());
        });
        assertThat(events).anyMatch(e -> "result".equals(e.type()) && "完成".equals(e.payload()));
    }

    @Test
    void twoWritePermissionDenialsEndTheTurnOnItsOwn() {
        InMemoryTaskStore tasks = new InMemoryTaskStore();
        java.util.concurrent.atomic.AtomicBoolean cancelled = new java.util.concurrent.atomic.AtomicBoolean();
        AtomicInteger cancelledAfterOne = new AtomicInteger(-1);
        AgentRunner runner = new AgentRunner() {
            @Override public AgentType type() { return AgentType.CLAUDE; }
            @Override public void run(AgentRunRequest req, AgentEventSink sink, Cancellation c) {
                c.onCancel(() -> cancelled.set(true));
                long seq = 0;
                for (int i = 1; i <= 2; i++) {
                    sink.emit(new AgentEvent(req.sessionId(), null, seq++, AgentEventType.TOOL_USE, "Edit", Instant.now()));
                    sink.emit(new AgentEvent(req.sessionId(), null, seq++, AgentEventType.TOOL_RESULT,
                            "EPERM: operation not permitted, open '/work/x.java'", Instant.now()));
                    if (i == 1) {
                        cancelledAfterOne.set(c.isCancelled() ? 1 : 0);
                    }
                }
                sink.emit(new AgentEvent(req.sessionId(), null, seq, AgentEventType.RESULT, "done.", Instant.now()));
            }
        };
        TaskService service = service(runner, tasks);
        String id = service.create(brief("Build widget")).id();
        await().atMost(Duration.ofSeconds(15)).until(() ->
                tasks.findTask(id).map(t -> t.status().name()).orElse("").equals("DONE"));
        assertThat(cancelledAfterOne.get()).isZero(); // one refusal is not yet an accident
        assertThat(cancelled).isTrue(); // two end the turn
    }

    @Test
    void aReadOnlyTurnThatCallsAFileWritingToolIsEnded() {
        InMemoryTaskStore tasks = new InMemoryTaskStore();
        InMemoryRunStore runs = new InMemoryRunStore();
        java.util.concurrent.atomic.AtomicBoolean cancelled = new java.util.concurrent.atomic.AtomicBoolean();
        java.util.concurrent.atomic.AtomicReference<List<String>> toolsSeen = new java.util.concurrent.atomic.AtomicReference<>();
        AgentRunner runner = new AgentRunner() {
            @Override public AgentType type() { return AgentType.CLAUDE; }
            @Override public void run(AgentRunRequest req, AgentEventSink sink, Cancellation c) {
                toolsSeen.set(req.allowedTools());
                c.onCancel(() -> cancelled.set(true));
                sink.emit(new AgentEvent(req.sessionId(), null, 0, AgentEventType.TOOL_USE, "Edit", Instant.now()));
                sink.emit(new AgentEvent(req.sessionId(), null, 1, AgentEventType.TEXT, "改了", Instant.now()));
                sink.emit(new AgentEvent(req.sessionId(), null, 2, AgentEventType.RESULT, "改了", Instant.now()));
            }
        };
        TaskService service = new TaskService(tasks, new InMemoryTaskPhaseStore(), new InMemoryTaskRunStateStore(), runs,
                List.of(runner), IMAGES, System.getProperty("java.io.tmpdir") + "/sa-test-" + UUID.randomUUID(), "", "", false,
                50, "tester", null, null, null, null, null);
        service.setHarnesses(List.of(new com.superagent.plugin.api.TaskHarness() {
            @Override public String kind() { return "general"; }
            @Override public com.superagent.plugin.api.HarnessState start(Task task, String delivery) {
                var st = new com.superagent.plugin.api.HarnessState();
                st.harness = "general";
                st.steps = new ArrayList<>(List.of(new com.superagent.plugin.api.HarnessState.Step("read", "读")));
                return st;
            }
            @Override public void drive(com.superagent.plugin.api.HarnessRun run) {
                var stp = run.state().current();
                run.begin(stp);
                com.superagent.plugin.api.HarnessHost.Turn t = run.readOnlyOn(null, "只读地看看", UUID.randomUUID().toString(),
                        true, "spec", 5);
                run.done(stp, t.text());
                run.finish("完成");
            }
        }));
        String id = service.create(brief("读一下")).id();
        await().atMost(Duration.ofSeconds(15)).until(() ->
                tasks.findTask(id).map(t -> t.status().name()).orElse("").equals("DONE"));

        assertThat(toolsSeen.get()).containsExactly("Read", "Grep", "Glob"); // read-only tools only
        assertThat(cancelled).as("the platform ended the read-only turn on the write tool").isTrue();
        assertThat(runs.listEvents(id)).anyMatch(e -> e.payload() != null && e.payload().contains("只读步骤里调用了改文件的工具（Edit）"));
        assertThat(tasks.findTask(id).orElseThrow().status()).isEqualTo(TaskStatus.DONE); // not an ERROR; the harness goes on
    }

    @Test
    void writeToolsAreRecognisedByNameOrLabel() {
        assertThat(TaskService.writesFiles("Edit")).isTrue();
        assertThat(TaskService.writesFiles("WriteFile: x.txt")).isTrue();
        assertThat(TaskService.writesFiles("apply_patch 1 file")).isTrue();
        assertThat(TaskService.writesFiles("Read")).isFalse();
        assertThat(TaskService.writesFiles("Shell: grep -rn foo")).isFalse();
        assertThat(TaskService.writesFiles(null)).isFalse();
    }

    @Test
    void permissionWordsInSourceOrAListingAreNotARefusal() {
        assertThat(TaskService.permissionFailure("EPERM: operation not permitted, open '/work/x.java'")).isTrue();
        assertThat(TaskService.permissionFailure("EACCES: permission denied, open '/work/x.java'")).isTrue();
        assertThat(TaskService.permissionFailure("PermissionError: [Errno 1] Operation not permitted")).isTrue();
        assertThat(TaskService.permissionFailure("touch: /tmp/x: Permission denied")).isTrue();
        assertThat(TaskService.permissionFailure("docs/x.html:157: FileAccess check for the agent")).isFalse();
        assertThat(TaskService.permissionFailure("1\tpackage com.x; // permission denied")).isFalse();
        assertThat(TaskService.permissionFailure("680\t    // eperm on write")).isFalse();
        assertThat(TaskService.permissionFailure("diff --git a/x b/x\n+permission denied")).isFalse();
        assertThat(TaskService.permissionFailure("all good")).isFalse();
        assertThat(TaskService.permissionFailure(null)).isFalse();
    }

    @Test
    void eventPollsReadOnlyTheNewPageAndTheOneBeforeIt() {
        InMemoryTaskStore tasks = new InMemoryTaskStore();
        InMemoryRunStore runs = new InMemoryRunStore();
        TaskService service = new TaskService(tasks, new InMemoryTaskPhaseStore(), new InMemoryTaskRunStateStore(), runs,
                List.of(new FakeRunner(() -> "done.")), IMAGES,
                System.getProperty("java.io.tmpdir") + "/sa-test-" + UUID.randomUUID(), "", "", false, 50, "tester",
                null, null, null, null, null);
        String id = service.create(brief("Build widget")).id();
        await().atMost(Duration.ofSeconds(5)).until(() ->
                tasks.findTask(id).map(t -> t.status().name()).orElse("").equals("DONE"));
        for (int i = 3; i < 10; i++) {
            runs.appendEvent(new AgentEvent(id, null, i, AgentEventType.TEXT, "part " + i, Instant.now()));
        }

        // Polling asks for what came after the newest event; the detail asks for the newest page and reports the total.
        assertThat(service.eventsFrom(id, "tester", 5, 3))
                .extracting(com.superagent.api.task.TaskEventDto::seq).containsExactly(6L, 7L, 8L);
        assertThat(service.eventsFrom(id, "tester", 9, 200)).isEmpty();
        assertThat(service.eventsBefore(id, "tester", 5, 2))
                .extracting(com.superagent.api.task.TaskEventDto::seq).containsExactly(3L, 4L);
        TaskDetailDto detail = service.detail(id, "tester");
        assertThat(detail.eventsTotal()).isEqualTo(10);
        assertThat(detail.events()).hasSize(10);
    }

    @Test
    void aStreamedAnswerWithAnEmptyResultIsNotLost() {
        InMemoryTaskStore tasks = new InMemoryTaskStore();
        AgentRunner runner = new AgentRunner() {
            @Override public AgentType type() { return AgentType.CLAUDE; }
            @Override public void run(AgentRunRequest req, AgentEventSink sink, Cancellation c) {
                // The CLI sometimes streams the answer and ends with an empty RESULT (seen at a delivery stop).
                sink.emit(new AgentEvent(req.sessionId(), null, 0, AgentEventType.TEXT,
                        "好的。\n\nACTION: MERGE dev-9", Instant.now()));
                sink.emit(new AgentEvent(req.sessionId(), null, 1, AgentEventType.RESULT, "", Instant.now()));
            }
        };
        TaskService service = service(runner, tasks);

        String id = service.create(brief("Build widget")).id();
        await().atMost(Duration.ofSeconds(5)).until(() ->
                tasks.findTask(id).map(t -> t.status().name()).orElse("").equals("DONE"));

        TaskDetailDto detail = service.detail(id, "tester");
        assertThat(detail.messages()).anyMatch(m -> m.role().equals("assistant")
                && m.content() != null && m.content().contains("ACTION: MERGE dev-9"));
    }

    @Test
    void pausesForConfirmationThenResumesToDone() {
        InMemoryTaskStore tasks = new InMemoryTaskStore();
        AtomicInteger turn = new AtomicInteger();
        // Turn 0 asks for confirmation; turn 1 (the resume) completes.
        AgentRunner runner = new FakeRunner(() ->
                turn.getAndIncrement() == 0 ? "NEEDS_CONFIRMATION: 用哪个数据库？" : "已按 PostgreSQL 完成。");
        TaskService service = service(runner, tasks);

        String id = service.create(brief("Ambiguous task")).id();
        await().atMost(Duration.ofSeconds(5)).until(() ->
                tasks.findTask(id).map(t -> t.status().name()).orElse("").equals("NEEDS_CONFIRMATION"));

        service.sendMessage(id, "tester", "用 PostgreSQL");
        await().atMost(Duration.ofSeconds(5)).until(() ->
                tasks.findTask(id).map(t -> t.status().name()).orElse("").equals("DONE"));

        assertThat(tasks.findTask(id).orElseThrow().progress()).isEqualTo(100);
    }

    @Test
    void anAnswerNamesTheQuestionItAnswersAndCountsOnce() {
        InMemoryTaskStore tasks = new InMemoryTaskStore();
        AtomicInteger turn = new AtomicInteger();
        TaskService service = service(new FakeRunner(() ->
                turn.getAndIncrement() == 0 ? "NEEDS_CONFIRMATION: 用哪个数据库？" : "已完成。"), tasks);
        String id = service.create(brief("Ambiguous task")).id();
        awaitStatus(tasks, id, "NEEDS_CONFIRMATION");

        var card = service.cards(List.of(id, "gone"), "tester").get(0);
        assertThat(card.mine()).isTrue();
        assertThat(card.question().text()).isEqualTo("用哪个数据库？");
        assertThat(service.cards(List.of(id), "someone")).isEmpty(); // not theirs, and in no project of theirs
        assertThatThrownBy(() -> service.reply(id, "someone", card.question().id(), "PostgreSQL", List.of(), List.of()))
                .isInstanceOf(TaskNotFoundException.class);
        assertThatThrownBy(() -> service.reply(id, "tester", "an-older-question", "PostgreSQL", List.of(), List.of()))
                .isInstanceOf(TaskQuestionChangedException.class).hasMessageContaining("已经更新");

        service.reply(id, "tester", card.question().id(), "用 PostgreSQL", List.of(), List.of());
        assertThatThrownBy(() -> service.reply(id, "tester", card.question().id(), "用 Postgres", List.of(), List.of()))
                .isInstanceOf(TaskQuestionChangedException.class).hasMessageContaining("已经回复过");
        awaitStatus(tasks, id, "DONE");
        assertThat(service.cards(List.of(id), "tester").get(0).question()).isNull();
    }

    @Test
    void projectTaskConfirmationsAreAnsweredByItsCreatorItsAssigneeOrTheProjectOwner() {
        InMemoryTaskStore tasks = new InMemoryTaskStore();
        AtomicInteger turn = new AtomicInteger();
        TaskService service = service(new FakeRunner(() ->
                turn.getAndIncrement() == 0 ? "NEEDS_CONFIRMATION: 用哪个数据库？" : "已完成。"), tasks);
        var projects = org.mockito.Mockito.mock(com.superagent.core.project.ProjectAccess.class);
        org.mockito.Mockito.when(projects.projectOfTask(org.mockito.ArgumentMatchers.anyString())).thenReturn(Optional.of("p1"));
        for (String member : List.of("tester", "bob", "carol")) {
            org.mockito.Mockito.when(projects.member("p1", member)).thenReturn(true);
        }
        org.mockito.Mockito.when(projects.owns("p1", "carol")).thenReturn(true);
        org.mockito.Mockito.when(projects.projectArchived("p1")).thenReturn(false);
        service.setProjects(projects);
        java.util.List<String> audited = new java.util.ArrayList<>();
        service.setAudit((actor, action, type, id, name, detail) -> audited.add(actor + "|" + action + "|" + id));

        String id = service.create(brief("项目里的确认")).id();
        awaitStatus(tasks, id, "NEEDS_CONFIRMATION");
        assertThatThrownBy(() -> service.sendMessage(id, "bob", "用 PostgreSQL"))
                .isInstanceOf(TaskForbiddenException.class).hasMessageContaining("确认");
        assertThat(audited).isEmpty();

        service.sendMessage(id, "tester", "用 PostgreSQL"); // the member who started it
        awaitStatus(tasks, id, "DONE");
        assertThat(audited).contains("tester|task.confirm|" + id);

        turn.set(0);
        String second = service.create(brief("项目里的第二个确认")).id();
        awaitStatus(tasks, second, "NEEDS_CONFIRMATION");
        service.reply(second, "carol", null, "用 MySQL", List.of(), List.of()); // the project owner
        awaitStatus(tasks, second, "DONE");
        assertThat(audited).contains("carol|task.confirm|" + second);
    }

    @Test
    void aFailedStepAlreadyRetriedOnceAsksForNewInformationInsteadOfTheSameReplyAgain() {
        assertThat(com.superagent.task.TaskService.bareRetry("继续")).isTrue();
        assertThat(com.superagent.task.TaskService.bareRetry("Confirmed. Go ahead as you proposed.")).isTrue();
        assertThat(com.superagent.task.TaskService.bareRetry("确认，按你的方案继续执行。")).isTrue();
        assertThat(com.superagent.task.TaskService.bareRetry("写入权限已恢复，继续")).isFalse();

        InMemoryTaskStore tasks = new InMemoryTaskStore();
        InMemoryTaskPhaseStore phases = new InMemoryTaskPhaseStore();
        TaskService service = service(new FakeRunner(() -> "done"), tasks, phases, 1);
        String id = service.create(brief("Fails the same way twice")).id();
        awaitStatus(tasks, id, "DONE");

        com.superagent.plugin.api.HarnessState st = new com.superagent.plugin.api.HarnessState();
        com.superagent.plugin.api.HarnessState.Step step = new com.superagent.plugin.api.HarnessState.Step("develop", "开发");
        step.status = com.superagent.plugin.api.HarnessState.Status.FAILED;
        step.note = "开发这一步没有改任何文件";
        step.failedNote = step.note;
        step.failedRetries = 1; // it already went round once with the same reply
        st.steps = new ArrayList<>(List.of(step));
        phases.save(id, st.toJson());
        tasks.save(tasks.findTask(id).orElseThrow().withStatus(com.superagent.core.task.TaskStatus.ERROR));

        assertThatThrownBy(() -> service.sendMessage(id, "tester", "继续"))
                .isInstanceOf(com.superagent.core.error.ConflictException.class)
                .hasMessageContaining("失败原因没变", "同样的回复不会再一次跑");
        // The card says so too instead of offering the same "继续" again.
        TaskCardDto.Question q = TaskQuestions.of(tasks.findTask(id).orElseThrow(), st, List::of, true);
        assertThat(q.text()).contains("不会再跑一遍").doesNotContain("回复「继续」");
    }

    @Test
    void aTaskWaitingForAnAnswerCanBeStopped() {
        InMemoryTaskStore tasks = new InMemoryTaskStore();
        TaskService service = service(new FakeRunner(() -> "NEEDS_CONFIRMATION: 用哪个数据库？"), tasks);
        String id = service.create(brief("Ambiguous task")).id();
        awaitStatus(tasks, id, "NEEDS_CONFIRMATION");

        service.stop(id, "tester");

        assertThat(tasks.findTask(id).orElseThrow().status().name()).isEqualTo("STOPPED");
        assertThat(service.cards(List.of(id), "tester").get(0).question()).isNull(); // nothing left to answer
    }

    @Test
    void superAgentSeesWhatAWaitingTaskAsksAndAnswersItOnceInTheOwnersPlace() {
        InMemoryTaskStore tasks = new InMemoryTaskStore();
        AtomicInteger turn = new AtomicInteger();
        TaskService service = service(new FakeRunner(() ->
                turn.getAndIncrement() == 0 ? "NEEDS_CONFIRMATION: 用哪个数据库？" : "已完成。"), tasks);
        String id = service.create(brief("Ambiguous task")).id();
        awaitStatus(tasks, id, "NEEDS_CONFIRMATION");

        var waiting = service.waitingTasks().stream().filter(w -> w.task().id().equals(id)).findFirst().orElseThrow();
        assertThat(waiting.kind()).isEqualTo(com.superagent.core.advancement.WaitKind.QUESTION); // a plain task's question
        assertThat(waiting.question().text()).isEqualTo("用哪个数据库？");
        assertThat(service.retryStronger(id, "tester", waiting.question().id(), "继续", "x")).isFalse(); // no flow to send round

        service.answerFor(id, "tester", waiting.question().id(), "用 PostgreSQL", "SuperAgent 替你回答了");
        assertThatThrownBy(() -> service.answerFor(id, "tester", waiting.question().id(), "用 PostgreSQL", "again"))
                .isInstanceOf(TaskQuestionChangedException.class);
        awaitStatus(tasks, id, "DONE");
        assertThat(service.waitingTasks()).noneMatch(w -> w.task().id().equals(id));
    }

    @Test
    void aTaskThatFailedForGoodIsOfferedToSuperAgentAsFailed() {
        InMemoryTaskStore tasks = new InMemoryTaskStore();
        InMemoryTaskPhaseStore phases = new InMemoryTaskPhaseStore();
        InMemoryTaskRunStateStore runStates = new InMemoryTaskRunStateStore();
        TaskService service = new TaskService(tasks, phases, runStates, new InMemoryRunStore(),
                List.of(new FakeRunner(() -> "done")), IMAGES,
                System.getProperty("java.io.tmpdir") + "/sa-test-" + UUID.randomUUID(),
                "", "", false, 5, "tester", null, null, null, null, null);
        String id = service.create(brief("Fails for good")).id();
        awaitStatus(tasks, id, "DONE");

        tasks.save(tasks.findTask(id).orElseThrow()
                .finished(com.superagent.core.task.TaskStatus.ERROR, 100, "boom"));
        runStates.save(new TaskRunState(id, null, 5, 5, java.time.Instant.now()));

        var failed = service.failedTasks().stream().filter(w -> w.task().id().equals(id)).findFirst().orElseThrow();
        assertThat(failed.kind()).isEqualTo(com.superagent.core.advancement.WaitKind.FAILED);
        assertThat(failed.question().text()).contains("boom").contains("已重试 5 次");

        runStates.save(new TaskRunState(id, null, 0, 1, java.time.Instant.now())); // still inside the retry budget
        assertThat(service.failedTasks()).noneMatch(w -> w.task().id().equals(id));
    }

    @Test
    void sendMessageToRunningTaskIsRejected() throws Exception {
        InMemoryTaskStore tasks = new InMemoryTaskStore();
        // Runner blocks so the task stays RUNNING while we poke it.
        AgentRunner slow = new AgentRunner() {
            @Override public AgentType type() { return AgentType.CLAUDE; }
            @Override public void run(AgentRunRequest req, AgentEventSink sink, Cancellation c) {
                try { Thread.sleep(800); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                sink.emit(new AgentEvent(req.sessionId(), null, 0, AgentEventType.RESULT, "done", Instant.now()));
            }
        };
        TaskService service = service(slow, tasks);
        String id = service.create(brief("Slow task")).id();

        await().atMost(Duration.ofSeconds(2)).until(() ->
                tasks.findTask(id).map(t -> t.status().name()).orElse("").equals("RUNNING"));
        assertThatThrownBy(() -> service.sendMessage(id, "tester", "hi")).isInstanceOf(TaskBusyException.class);
    }

    @Test
    void theListIsPagedNewestFirstAndAPagePastTheEndShowsTheLastOne() throws InterruptedException {
        TaskService service = service(new FakeRunner(() -> "done."), new InMemoryTaskStore());
        for (String title : List.of("A", "B", "C")) {
            service.create(brief(title));
            Thread.sleep(5); // distinct creation times, so "newest first" is well defined
        }

        TaskPageDto first = service.page("tester", null, 1, 2);
        assertThat(first.total()).isEqualTo(3);
        assertThat(first.items()).extracting(TaskDto::title).containsExactly("C", "B");
        assertThat(service.page("tester", null, 2, 2).items()).extracting(TaskDto::title).containsExactly("A");
        assertThat(service.page("tester", null, 9, 2).page()).isEqualTo(2);
    }

    @Test
    void theListCanBeSearchedByTitle() {
        TaskService service = service(new FakeRunner(() -> "done."), new InMemoryTaskStore());
        service.create(brief("开发需求 #1：需求父子化"));
        service.create(brief("市场调研：竞品定价"));
        service.create(brief("周报整理"));

        assertThat(service.page("tester", null, null, null, null, null, "需求", 1, 20).items())
                .extracting(TaskDto::title).containsExactly("开发需求 #1：需求父子化");
        assertThat(service.page("tester", null, null, null, null, null, "  调研 ", 1, 20).items())
                .extracting(TaskDto::title).containsExactly("市场调研：竞品定价");
        assertThat(service.page("tester", null, null, null, null, null, "不存在", 1, 20).total()).isZero();
        assertThat(service.page("tester", null, null, null, null, null, "  ", 1, 20).total()).isEqualTo(3);
    }

    @Test
    void someoneElsesTaskDoesNotExistForYou() {
        TaskService service = service(new FakeRunner(() -> "done."), new InMemoryTaskStore());
        String id = service.create(brief("Mine"), "alice").id();

        assertThat(service.list("bob")).isEmpty();
        assertThat(service.page("bob", null, 1, 20).total()).isZero();
        assertThat(service.stats("bob").total()).isZero();
        assertThatThrownBy(() -> service.detail(id, "bob")).isInstanceOf(TaskNotFoundException.class);
        assertThatThrownBy(() -> service.sendMessage(id, "bob", "hi")).isInstanceOf(TaskNotFoundException.class);
        assertThatThrownBy(() -> service.delete(id, "bob")).isInstanceOf(TaskNotFoundException.class);
        assertThat(service.list("alice")).extracting(TaskDto::title).containsExactly("Mine");
    }

    @Test
    void aTaskIsOnlyCreatedOnceItsMaterialsCanBeRead() {
        InMemoryTaskStore tasks = new InMemoryTaskStore();
        TaskService service = service(new FakeRunner(() -> "done."), tasks);
        service.useLinkReader((url, user) -> {
            if (url.contains("private")) {
                throw new com.superagent.core.link.UnreadableLinkException(url, "这篇飞书文档不是公开的", "在「连接」里授权飞书文档");
            }
            return new com.superagent.core.link.LinkContent(url, "课程介绍", "正文", com.superagent.core.link.LinkContent.PUBLIC, true);
        });

        assertThatThrownBy(() -> service.create(new CreateTaskRequest("写脚本",
                "资料：https://x.feishu.cn/docx/public 和 https://x.feishu.cn/docx/private", null, null, null, null, null, null, null), "alice"))
                .isInstanceOf(com.superagent.core.link.UnreadableMaterialsException.class)
                .hasMessageContaining("https://x.feishu.cn/docx/private").hasMessageContaining("不是公开的").hasMessageContaining("授权");
        assertThat(tasks.listTasks()).isEmpty();

        // Only the links named as its materials are checked: the page it is to publish to isn't one of them.
        TaskDto t = service.create(new CreateTaskRequest("写脚本",
                "读 https://x.feishu.cn/docx/public，写完发到 https://admin.example.com/private", null, null, null, null, null, null, null),
                "alice", null, null, null, List.of("https://x.feishu.cn/docx/public"));
        assertThat(tasks.findTask(t.id()).orElseThrow().brief())
                .contains("## 已读取的外部资料", "- 课程介绍（https://x.feishu.cn/docx/public）");
    }

    @Test
    void tasksCanLinkToThePoolButCannotLinkAcrossProjects() {
        TaskService service = service(new FakeRunner(() -> "done"), new InMemoryTaskStore());
        var links = org.mockito.Mockito.mock(com.superagent.core.requirement.RequirementTaskLinks.class);
        service.setRequirementLinks(links);
        var projects = org.mockito.Mockito.mock(com.superagent.core.project.ProjectAccess.class);
        org.mockito.Mockito.when(projects.projectOfAgent("a1")).thenReturn(Optional.of("p1"));
        service.setProjects(projects);

        var pool = new CreateTaskRequest("做需求", "完成需求", null, null, null, null, null, null,
                "general", null, null, null, null, null, "#1", null, "pool");
        var cross = new CreateTaskRequest("跨项目需求", "完成需求", null, null, null, null, null, null,
                "general", null, null, null, null, null, "#1", null, "p2");

        assertThatThrownBy(() -> service.create(cross, "tester", "a1", null, null))
                .hasMessageContaining("同一项目");
        String id = service.create(pool, "tester", "a1", null, null).id();
        org.mockito.Mockito.verify(links).check("", "#1");
        org.mockito.Mockito.verify(links).link(id, "", "#1", "agent:a1");
    }

    @Test
    void aTaskCanLinkToSeveralRequirements() {
        TaskService service = service(new FakeRunner(() -> "done"), new InMemoryTaskStore());
        var links = org.mockito.Mockito.mock(com.superagent.core.requirement.RequirementTaskLinks.class);
        org.mockito.Mockito.when(links.link(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyString())).thenReturn(List.of());
        service.setRequirementLinks(links);

        var request = new CreateTaskRequest("做需求", "完成需求", null, null, null, null, null, null,
                "general", null, null, null, null, null, "#1, #2", null, "pool");
        String id = service.create(request, "tester", "a1", null, null).id();

        var inOrder = org.mockito.Mockito.inOrder(links);
        inOrder.verify(links).check("", "#1");
        inOrder.verify(links).check("", "#2");
        inOrder.verify(links).link(id, "", "#1", "agent:a1");
        inOrder.verify(links).link(id, "", "#2", "agent:a1");
    }

    @Test
    void oneInvalidRequirementFailsTheWholeTaskAndLinksNone() {
        InMemoryTaskStore tasks = new InMemoryTaskStore();
        TaskService service = service(new FakeRunner(() -> "done"), tasks);
        var links = org.mockito.Mockito.mock(com.superagent.core.requirement.RequirementTaskLinks.class);
        org.mockito.Mockito.doThrow(new IllegalArgumentException("#2 还没被批准")).when(links).check("", "#2");
        service.setRequirementLinks(links);

        var request = new CreateTaskRequest("做需求", "完成需求", null, null, null, null, null, null,
                "general", null, null, null, null, null, "#1,#2", null, "pool");
        assertThatThrownBy(() -> service.create(request, "tester", "a1", null, null))
                .hasMessageContaining("#2");
        assertThat(tasks.listTasks()).isEmpty();
        org.mockito.Mockito.verify(links, org.mockito.Mockito.never())
                .link(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyString(),
                        org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyString());
    }

    @Test
    void missingTaskYields404() {
        TaskService service = service(new FakeRunner(() -> "x"), new InMemoryTaskStore());
        assertThatThrownBy(() -> service.detail("nope", "tester")).isInstanceOf(TaskNotFoundException.class);
    }

    @Test
    void sequentialTasksReuseTheSameSession() {
        InMemoryTaskStore tasks = new InMemoryTaskStore();
        List<String> sessionIds = Collections.synchronizedList(new ArrayList<>());
        TaskService service = service(new FakeRunner(() -> "done.", sessionIds), tasks, 5);

        String a = service.create(brief("A")).id();
        await().atMost(Duration.ofSeconds(5)).until(() ->
                tasks.findTask(a).map(t -> t.status().name()).orElse("").equals("DONE"));
        String b = service.create(brief("B")).id();
        await().atMost(Duration.ofSeconds(5)).until(() ->
                tasks.findTask(b).map(t -> t.status().name()).orElse("").equals("DONE"));

        assertThat(sessionIds).hasSize(2);
        assertThat(sessionIds.get(0)).isEqualTo(sessionIds.get(1)); // B reused A's now-idle session
    }

    @Test
    void overCapTasksQueueUntilASessionFrees() {
        InMemoryTaskStore tasks = new InMemoryTaskStore();
        CountDownLatch gate = new CountDownLatch(1);
        AtomicInteger calls = new AtomicInteger();
        AgentRunner runner = new AgentRunner() {
            @Override public AgentType type() { return AgentType.CLAUDE; }
            @Override public void run(AgentRunRequest req, AgentEventSink sink, Cancellation c) {
                if (calls.getAndIncrement() == 0) {
                    try { gate.await(3, TimeUnit.SECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                }
                sink.emit(new AgentEvent(req.sessionId(), null, 0, AgentEventType.RESULT, "done", Instant.now()));
            }
        };
        TaskService service = service(runner, tasks, 1); // one parallel slot per owner

        String a = service.create(brief("A")).id();
        await().atMost(Duration.ofSeconds(2)).until(() ->
                tasks.findTask(a).map(t -> t.status().name()).orElse("").equals("RUNNING"));
        String b = service.create(brief("B")).id();
        // cap reached and A still busy -> B waits in the queue (not started)
        assertThat(tasks.findTask(b).orElseThrow().status().name()).isEqualTo("PENDING");

        gate.countDown(); // A finishes, its session frees, B is dispatched
        await().atMost(Duration.ofSeconds(5)).until(() ->
                tasks.findTask(a).map(t -> t.status().name()).orElse("").equals("DONE"));
        await().atMost(Duration.ofSeconds(5)).until(() ->
                tasks.findTask(b).map(t -> t.status().name()).orElse("").equals("DONE"));
    }



    @Test
    void recoverResumesAnOrphanedRunningTask() {
        InMemoryTaskStore tasks = new InMemoryTaskStore();
        TaskService service = service(new FakeRunner(() -> "交付完成。"), tasks);

        String id = service.create(brief("orphan")).id();
        await().atMost(Duration.ofSeconds(5)).until(() ->
                tasks.findTask(id).map(t -> t.status().name()).orElse("").equals("DONE"));

        // Simulate a crash: the store still says RUNNING but nothing is executing it.
        tasks.save(tasks.findTask(id).orElseThrow().withStatus(com.superagent.core.task.TaskStatus.RUNNING));
        assertThat(service.activeTaskIds()).doesNotContain(id);

        service.recover(id); // the watchdog's action
        await().atMost(Duration.ofSeconds(5)).until(() ->
                tasks.findTask(id).map(t -> t.status().name()).orElse("").equals("DONE"));
    }

    /** A task from before the Workers, its workspace on this server: it ends with why, and isn't retried. */
    @Test
    void aTaskWhoseWorkspaceWasLeftOnThisServerEndsAndIsNotRetried() {
        InMemoryTaskStore tasks = new InMemoryTaskStore();
        java.util.concurrent.atomic.AtomicInteger runs = new java.util.concurrent.atomic.AtomicInteger();
        TaskService service = service(new FakeRunner(() -> {
            runs.incrementAndGet();
            return "交付完成。";
        }), tasks);
        String id = service.create(brief("from before")).id();
        awaitStatus(tasks, id, "DONE");

        // Now the Workers: its workspace (made here before) can't be used.
        service.setPlacement(org.mockito.Mockito.mock(com.superagent.worker.hub.WorkspacePlacement.class));
        tasks.save(tasks.findTask(id).orElseThrow().withStatus(com.superagent.core.task.TaskStatus.RUNNING));
        service.recover(id);

        awaitStatus(tasks, id, "ERROR");
        assertThat(tasks.findTask(id).orElseThrow().error()).contains("执行环境已切到执行机器", "请重新发起");
        assertThat(runs).as("nothing ran").hasValue(1);
    }

    /** Records each agent run's session wiring; blocks the run whose 1-based index is {@code blockAt} until released. */
    private static final class RecordingRunner implements AgentRunner {
        record Call(String sessionId, String resumeId, String workspaceDir, int images) { }
        final List<Call> calls = Collections.synchronizedList(new ArrayList<>());
        final CountDownLatch gate = new CountDownLatch(1);
        final int blockAt;
        RecordingRunner(int blockAt) { this.blockAt = blockAt; }
        @Override public AgentType type() { return AgentType.CLAUDE; }
        @Override public void run(AgentRunRequest req, AgentEventSink sink, Cancellation c) {
            calls.add(new Call(req.sessionId(), req.agentSessionId(), req.workspaceDir(), req.images().size()));
            if (calls.size() == blockAt) {
                try { gate.await(5, TimeUnit.SECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            }
            sink.emit(new AgentEvent(req.sessionId(), null, 0, AgentEventType.RESULT, "done", Instant.now()));
        }
    }

    private static void awaitStatus(InMemoryTaskStore tasks, String id, String status) {
        await().atMost(Duration.ofSeconds(5)).until(() ->
                tasks.findTask(id).map(t -> t.status().name()).orElse("").equals(status));
    }

    @Test
    void aTurnedOffPluginTakesNoNewTaskAndStopsItsWaitingOnes() {
        InMemoryTaskStore tasks = new InMemoryTaskStore();
        TaskService service = service(new FakeRunner(() -> "done."), tasks);
        service.setHarnesses(List.of(new com.superagent.task.plugin.DemoFlow()));
        java.util.Map<String, String> saved = new java.util.HashMap<>();
        com.superagent.core.settings.SystemSettingStore store = new com.superagent.core.settings.SystemSettingStore() {
            @Override public java.util.Map<String, String> all() { return saved; }
            @Override public void put(String key, String value) { if (value == null) saved.remove(key); else saved.put(key, value); }
        };
        PluginAvailability availability = new PluginAvailability(store);
        PluginSettings settings = new PluginSettings(store, List.of(new com.superagent.task.plugin.DemoFlow()), availability);
        service.setPluginAvailability(availability);
        service.setPluginSettings(settings);

        // A task created while the plugin is on stops waiting; turning the plugin off ends it instead of continuing.
        String id = service.create(new CreateTaskRequest("x", "做", null, "/code/app", null, null, null, null, null)).id();
        awaitStatus(tasks, id, "NEEDS_CONFIRMATION");
        availability.set("demo", false);
        assertThatThrownBy(() -> settings.save("demo", java.util.Map.of("rounds", "3"))).hasMessageContaining("已停用");
        service.sendMessage(id, "tester", "继续");
        awaitStatus(tasks, id, "STOPPED");

        // Creating one by name is refused; one that would have been claimed is created as general.
        assertThatThrownBy(() -> service.create(new CreateTaskRequest("x", "做", null, "/code/app", null, null, null, null, "demo")))
                .hasMessageContaining("已被管理员停用：demo");
        String general = service.create(new CreateTaskRequest("y", "做", null, "/code/other", null, null, null, null, null)).id();
        assertThat(tasks.findTask(general).orElseThrow().flow()).isNotEqualTo("demo");
    }

    @Test
    void steeringImagesGoToTheNextTurnOnlyAndShowOnTheMessage() {
        InMemoryTaskStore tasks = new InMemoryTaskStore();
        RecordingRunner runner = new RecordingRunner(0);
        TaskService service = new TaskService(tasks, new InMemoryTaskPhaseStore(), new InMemoryTaskRunStateStore(),
                new InMemoryRunStore(), List.of(runner), IMAGES,
                System.getProperty("java.io.tmpdir") + "/sa-test-" + UUID.randomUUID(), "", "", false, 5, "tester", null, null, null, null, null);
        String id = service.create(brief("A")).id();
        awaitStatus(tasks, id, "DONE");

        service.sendMessage(id, "tester", "", List.of(new ImageUploadDto("image/png", PNG)), List.of()); // image-only is allowed
        awaitStatus(tasks, id, "DONE");
        assertThat(runner.calls.get(1).images()).isEqualTo(1);
        assertThat(service.detail(id, "tester").messages()).filteredOn(m -> m.role().equals("user")).singleElement()
                .satisfies(m -> assertThat(m.images()).singleElement().asString()
                        .startsWith("/api/v1/tasks/" + id + "/messages/"));

        service.sendMessage(id, "tester", "and now without one");
        awaitStatus(tasks, id, "DONE");
        assertThat(runner.calls.get(2).images()).isZero();
    }

    @Test
    void steeringResumesTheTasksOwnSessionEvenAfterARestart() {
        InMemoryTaskStore tasks = new InMemoryTaskStore();
        InMemoryTaskPhaseStore phases = new InMemoryTaskPhaseStore();
        InMemoryTaskRunStateStore runStates = new InMemoryTaskRunStateStore();
        InMemoryRunStore runStore = new InMemoryRunStore();
        RecordingRunner runner = new RecordingRunner(0);
        String root = System.getProperty("java.io.tmpdir") + "/sa-test-" + UUID.randomUUID();
        TaskService service = new TaskService(tasks, phases, runStates, runStore, List.of(runner), IMAGES,
                root, "", "", false, 5, "tester", null, null, null, null, null);

        String id = service.create(brief("A")).id();
        awaitStatus(tasks, id, "DONE");
        RecordingRunner.Call first = runner.calls.get(0);
        assertThat(first.resumeId()).isNull(); // first turn mints the session

        service.sendMessage(id, "tester", "fix the edge case");
        awaitStatus(tasks, id, "DONE");
        RecordingRunner.Call steer = runner.calls.get(1);
        assertThat(steer.sessionId()).isEqualTo(first.sessionId());
        assertThat(steer.resumeId()).isEqualTo(first.sessionId()); // --resume, not a new session
        assertThat(steer.workspaceDir()).isEqualTo(first.workspaceDir());
        assertThat(service.detail(id, "tester").task().sessionId()).isEqualTo(first.sessionId());

        // A new process starts with an empty pool: steering must still resume the same session.
        TaskService restarted = new TaskService(tasks, phases, runStates, runStore, List.of(runner), IMAGES,
                root, "", "", false, 5, "tester", null, null, null, null, null);
        restarted.restoreSessions(); // what each company's start does
        restarted.sendMessage(id, "tester", "one more fix");
        awaitStatus(tasks, id, "DONE");
        RecordingRunner.Call afterRestart = runner.calls.get(2);
        assertThat(afterRestart.resumeId()).isEqualTo(first.sessionId());
        assertThat(afterRestart.workspaceDir()).isEqualTo(first.workspaceDir());
    }

    @Test
    void aTaskWhoseWorkspaceSatOnAWorkerIsStillRecoveredOntoItsOwnSession() {
        InMemoryTaskStore tasks = new InMemoryTaskStore();
        InMemoryTaskPhaseStore phases = new InMemoryTaskPhaseStore();
        InMemoryTaskRunStateStore runStates = new InMemoryTaskRunStateStore();
        InMemoryRunStore runStore = new InMemoryRunStore();
        RecordingRunner runner = new RecordingRunner(0);
        String root = System.getProperty("java.io.tmpdir") + "/sa-test-" + UUID.randomUUID();
        TaskService service = new TaskService(tasks, phases, runStates, runStore, List.of(runner), IMAGES,
                root, "", "", false, 5, "tester", null, null, null, null, null);
        String id = service.create(brief("A")).id();
        awaitStatus(tasks, id, "DONE");
        String session = runner.calls.get(0).sessionId();

        // The run sat on an embedded Worker, whose drive root makes the workspace a worker: reference, not a path.
        String onAWorker = "worker:embedded:D:/work/acme/tester/tasks/" + session;
        tasks.save(tasks.findTask(id).orElseThrow().withWorkspaceDir(onAWorker).started());
        assertThat(service.list("tester")).extracting(com.superagent.api.task.TaskDto::sessionId)
                .containsExactly(session); // was: InvalidPathException "Illegal char <:>"

        // What the watchdog does with the stalled run: it resumes the conversation its workspace names.
        TaskService restarted = new TaskService(tasks, phases, runStates, runStore, List.of(runner), IMAGES,
                root, "", "", false, 5, "tester", null, null, null, null, null);
        restarted.recover(id);
        awaitStatus(tasks, id, "DONE");
        assertThat(runner.calls.get(1).sessionId()).isEqualTo(session);
        assertThat(runner.calls.get(1).resumeId()).isEqualTo(session); // --resume, not a fresh conversation
        assertThat(runner.calls.get(1).workspaceDir()).isEqualTo(onAWorker);
    }

    @Test
    void steeringWaitsWhileAnotherTaskHoldsTheSession() {
        InMemoryTaskStore tasks = new InMemoryTaskStore();
        RecordingRunner runner = new RecordingRunner(2); // block task B's run
        TaskService service = service(runner, tasks, 5);

        String a = service.create(brief("A")).id();
        awaitStatus(tasks, a, "DONE");
        String b = service.create(brief("B")).id(); // reuses A's now-idle session
        await().atMost(Duration.ofSeconds(5)).until(() -> runner.calls.size() == 2);
        assertThat(runner.calls.get(1).sessionId()).isEqualTo(runner.calls.get(0).sessionId());

        service.sendMessage(a, "tester", "rework");
        assertThat(tasks.findTask(a).orElseThrow().status().name()).isEqualTo("PENDING");
        assertThatThrownBy(() -> service.sendMessage(a, "tester", "again")).isInstanceOf(TaskBusyException.class);

        runner.gate.countDown(); // B finishes and frees the session; A's steering run takes it
        awaitStatus(tasks, b, "DONE");
        awaitStatus(tasks, a, "DONE");
        assertThat(runner.calls).hasSize(3);
        assertThat(runner.calls.get(2).resumeId()).isEqualTo(runner.calls.get(0).sessionId());
    }

    /** Records which session each run used; one per CLI type. */
    private static final class TypedRunner implements AgentRunner {
        final AgentType type;
        final List<RecordingRunner.Call> calls;
        TypedRunner(AgentType type, List<RecordingRunner.Call> calls) { this.type = type; this.calls = calls; }
        @Override public AgentType type() { return type; }
        @Override public void run(AgentRunRequest req, AgentEventSink sink, Cancellation c) {
            calls.add(new RecordingRunner.Call(req.sessionId(), req.agentSessionId(), req.workspaceDir(), req.images().size()));
            sink.emit(new AgentEvent(req.sessionId(), null, 0, AgentEventType.RESULT, "done", Instant.now()));
        }
    }

    private static CreateTaskRequest briefFor(String title, String agent, String model) {
        return new CreateTaskRequest(title, "Do it.", null, null, null, null, model, agent, "general");
    }

    @Test
    void sessionsAreReusedOnlyWithinTheSameCli() {
        InMemoryTaskStore tasks = new InMemoryTaskStore();
        List<RecordingRunner.Call> claude = Collections.synchronizedList(new ArrayList<>());
        List<RecordingRunner.Call> codex = Collections.synchronizedList(new ArrayList<>());
        TaskService service = new TaskService(tasks, new InMemoryTaskPhaseStore(), new InMemoryTaskRunStateStore(),
                new InMemoryRunStore(), List.of(new TypedRunner(AgentType.CLAUDE, claude), new TypedRunner(AgentType.CODEX, codex)), IMAGES,
                System.getProperty("java.io.tmpdir") + "/sa-test-" + UUID.randomUUID(), "", "", false, 5, "tester", null, null, null, null, null);

        String a = service.create(briefFor("A", "claude", null)).id();
        awaitStatus(tasks, a, "DONE");
        String b = service.create(briefFor("B", "codex", "gpt-6-sol")).id();
        awaitStatus(tasks, b, "DONE");
        String c = service.create(briefFor("C", "claude", "claude-opus-5-5")).id();
        awaitStatus(tasks, c, "DONE");

        assertThat(codex.get(0).sessionId()).isNotEqualTo(claude.get(0).sessionId()); // codex never takes a claude session
        assertThat(claude.get(1).sessionId()).isEqualTo(claude.get(0).sessionId());   // the next claude task reuses it
        assertThat(service.detail(b, "tester").task().agentType()).isEqualTo("codex");
        assertThat(service.detail(b, "tester").task().model()).isEqualTo("gpt-6-sol");
    }

    /** Records each run's wiring and prompt; what it answers is up to the test (by 0-based call index). */
    private static final class PromptRunner implements AgentRunner {
        record Call(String sessionId, String resumeId, String workspaceDir, String prompt) { }
        final List<Call> calls = Collections.synchronizedList(new ArrayList<>());
        final java.util.function.IntFunction<String> answer; // null: the turn fails with no output
        PromptRunner(java.util.function.IntFunction<String> answer) { this.answer = answer; }
        @Override public AgentType type() { return AgentType.CLAUDE; }
        @Override public void run(AgentRunRequest req, AgentEventSink sink, Cancellation c) {
            int n = calls.size();
            calls.add(new Call(req.sessionId(), req.agentSessionId(), req.workspaceDir(), req.prompt()));
            String out = answer.apply(n);
            sink.emit(new AgentEvent(req.sessionId(), null, 0, out == null ? AgentEventType.ERROR : AgentEventType.RESULT,
                    out == null ? "API Error: 400 Invalid `signature` in `thinking` block" : out, Instant.now()));
        }
    }

    @Test
    void aTaskOnAnotherModelGetsANewConversationInTheSameWorkspaceAndAReusedOneIsToldItIsANewTask() {
        InMemoryTaskStore tasks = new InMemoryTaskStore();
        PromptRunner runner = new PromptRunner(n -> "done");
        TaskService service = service(runner, tasks);

        awaitStatus(tasks, service.create(briefFor("A", "claude", "claude-sonnet-5-5")).id(), "DONE");
        awaitStatus(tasks, service.create(briefFor("B", "claude", "claude-opus-5-5")).id(), "DONE");
        String c = service.create(briefFor("C", "claude", "claude-opus-5-5")).id();
        awaitStatus(tasks, c, "DONE");

        PromptRunner.Call a = runner.calls.get(0), b = runner.calls.get(1), third = runner.calls.get(2);
        // B can't resume A's conversation on another model; it keeps the workspace in a conversation of its own.
        assertThat(b.workspaceDir()).isEqualTo(a.workspaceDir());
        assertThat(b.sessionId()).isNotEqualTo(a.sessionId());
        assertThat(b.resumeId()).isNull();
        // C, on B's model, carries on B's conversation and is told where its own task starts.
        assertThat(third.resumeId()).isEqualTo(b.sessionId());
        assertThat(third.prompt()).startsWith(TaskService.NEW_TASK_NOTE).contains("Do it.");
        assertThat(service.detail(c, "tester").task().sessionId()).isEqualTo(b.sessionId());
    }


    @Test
    void afterARestartNewTasksReuseSessionsFinishedTasksLeft() {
        InMemoryTaskStore tasks = new InMemoryTaskStore();
        InMemoryTaskPhaseStore phases = new InMemoryTaskPhaseStore();
        InMemoryTaskRunStateStore runStates = new InMemoryTaskRunStateStore();
        InMemoryRunStore runStore = new InMemoryRunStore();
        RecordingRunner runner = new RecordingRunner(0);
        String root = System.getProperty("java.io.tmpdir") + "/sa-test-" + UUID.randomUUID();
        TaskService first = new TaskService(tasks, phases, runStates, runStore, List.of(runner), IMAGES, root, "", "", false, 5, "tester", null, null, null, null, null);
        String a = first.create(brief("A")).id();
        awaitStatus(tasks, a, "DONE");

        TaskService restarted = new TaskService(tasks, phases, runStates, runStore, List.of(runner), IMAGES, root, "", "", false, 5, "tester", null, null, null, null, null);
        restarted.restoreSessions(); // what each company's start does
        String b = restarted.create(brief("B")).id();
        awaitStatus(tasks, b, "DONE");
        assertThat(runner.calls.get(1).sessionId()).isEqualTo(runner.calls.get(0).sessionId());
        assertThat(runner.calls.get(1).resumeId()).isEqualTo(runner.calls.get(0).sessionId()); // resumed, not re-minted
    }

    @Test
    void creatingATaskForACliWithoutARunnerIsRejected() {
        TaskService service = service(new FakeRunner(() -> "x"), new InMemoryTaskStore());
        assertThatThrownBy(() -> service.create(briefFor("K", "kimi", null))).isInstanceOf(IllegalArgumentException.class);
        assertThat(service.list("tester")).isEmpty();
    }

    @Test
    void anAgentFailureFailsTheTaskInsteadOfPausingAtAGate() {
        InMemoryTaskStore tasks = new InMemoryTaskStore();
        AgentRunner failing = new AgentRunner() {
            @Override public AgentType type() { return AgentType.CLAUDE; }
            @Override public void run(AgentRunRequest req, AgentEventSink sink, Cancellation c) {
                sink.emit(new AgentEvent(req.sessionId(), null, 0, AgentEventType.ERROR, "boom: cli crashed", Instant.now()));
            }
        };
        TaskService service = service(failing, tasks);
        String id = service.create(coding("写点代码")).id();
        awaitStatus(tasks, id, "ERROR");
        assertThat(tasks.findTask(id).orElseThrow().error()).contains("boom: cli crashed");
    }

    @Test
    void aFailureTheWatchdogWillRetryIsNotNewsAndTheLastOneIsToldOnceWithModelAndRetries() {
        List<String> causes = List.of("disk full", "network down", "quota hit", "cli crashed", "timeout");
        java.util.concurrent.atomic.AtomicInteger run = new java.util.concurrent.atomic.AtomicInteger();
        List<com.superagent.core.notice.NoticeEvents.TaskStatusChanged> errors = failingService(
                () -> "boom: " + causes.get(Math.min(run.getAndIncrement(), causes.size() - 1)));
        String id = failingTask;
        for (int n = 1; n <= 5; n++) {
            int expected = n;
            await().atMost(Duration.ofSeconds(5)).until(() -> errors.size() == expected);
            if (n < 5) {
                failing.recover(id);
            }
        }
        assertThat(errors.subList(0, 4)).allMatch(e -> e.retrying());
        var last = errors.get(4);
        assertThat(last.retrying()).isFalse();
        assertThat(last.error()).contains("已重试 4 次", "boom: timeout", "模型");
        failing.recover(id); // budget used up: nothing more is published
        assertThat(errors).hasSize(5);
    }

    @Test
    void aRetryGoesOnInTheTasksOwnConversationUnlessTheApiRejectsIt() {
        List<String> causes = List.of("boom: cli crashed", "API Error: 400 invalid_request_error: thinking block", "boom: timeout");
        java.util.concurrent.atomic.AtomicInteger run = new java.util.concurrent.atomic.AtomicInteger();
        List<com.superagent.core.notice.NoticeEvents.TaskStatusChanged> errors = failingService(() -> causes.get(run.getAndIncrement()));
        for (int n = 1; n <= 2; n++) {
            int expected = n;
            await().atMost(Duration.ofSeconds(5)).until(() -> errors.size() == expected);
            failing.recover(failingTask);
        }
        await().atMost(Duration.ofSeconds(5)).until(() -> failingRuns.size() == 3);
        assertThat(failingRuns.get(1)).startsWith("resume "); // a crash: same conversation, context kept
        assertThat(failingRuns.get(2)).isEqualTo("new");     // a conversation the API rejects is left for a new one
    }

    @Test
    void theSameFailureTwiceInARowIsNotRetriedAgain() {
        // e.g. a git command the repository's setup always rejects: a fresh session can't change that
        List<com.superagent.core.notice.NoticeEvents.TaskStatusChanged> errors = failingService(
                () -> "boom: git add failed at 10:48:" + System.nanoTime() % 60);
        await().atMost(Duration.ofSeconds(5)).until(() -> errors.size() == 1);
        assertThat(errors.get(0).retrying()).isTrue();
        failing.recover(failingTask);
        await().atMost(Duration.ofSeconds(5)).until(() -> errors.size() == 2);
        assertThat(errors.get(1).retrying()).isFalse();
        assertThat(errors.get(1).error()).contains("已重试 1 次", "连续两次同样的错误", "自己的默认模型").doesNotContain("模型 null");
        failing.recover(failingTask);
        assertThat(errors).hasSize(2);

        // The owner's "continue" (say, once the cause is fixed) runs the same task again, on the spot.
        assertThat(failing.resume(failingTask, "tester").id()).isEqualTo(failingTask);
        await().atMost(Duration.ofSeconds(5)).until(() -> errors.size() == 3);
    }

    private TaskService failing;
    private String failingTask;
    /** Per run of {@link #failingService}: "new" for a fresh conversation, else "resume <id>". */
    private final List<String> failingRuns = Collections.synchronizedList(new ArrayList<>());

    /** A service whose every run fails with the next of {@code cause}; its task is started right away. */
    private List<com.superagent.core.notice.NoticeEvents.TaskStatusChanged> failingService(java.util.function.Supplier<String> cause) {
        AgentRunner runner = new AgentRunner() {
            @Override public AgentType type() { return AgentType.CLAUDE; }
            @Override public void run(AgentRunRequest req, AgentEventSink sink, Cancellation c) {
                failingRuns.add(req.agentSessionId() == null ? "new" : "resume " + req.agentSessionId());
                sink.emit(new AgentEvent(req.sessionId(), null, 0, AgentEventType.ERROR, cause.get(), Instant.now()));
            }
        };
        List<com.superagent.core.notice.NoticeEvents.TaskStatusChanged> errors = Collections.synchronizedList(new ArrayList<>());
        failing = new TaskService(new InMemoryTaskStore(), new InMemoryTaskPhaseStore(), new InMemoryTaskRunStateStore(),
                new InMemoryRunStore(), List.of(runner), IMAGES, System.getProperty("java.io.tmpdir") + "/sa-test-" + UUID.randomUUID(),
                "", "", false, 50, "tester", null, null, null,
                e -> { if (e instanceof com.superagent.core.notice.NoticeEvents.TaskStatusChanged t && t.status().equals("error")) errors.add(t); },
                null);
        failingTask = failing.create(coding("写点代码")).id();
        return errors;
    }

    /** The user's case: A's session was later taken by B, which now waits for a confirmation. */
    @Test
    void steeringRunsInASessionReservedByAnotherWaitingTaskAndHandsTheReservationBack() {
        InMemoryTaskStore tasks = new InMemoryTaskStore();
        List<RecordingRunner.Call> calls = Collections.synchronizedList(new ArrayList<>());
        AtomicInteger n = new AtomicInteger();
        AgentRunner runner = new AgentRunner() {
            @Override public AgentType type() { return AgentType.CLAUDE; }
            @Override public void run(AgentRunRequest req, AgentEventSink sink, Cancellation c) {
                calls.add(new RecordingRunner.Call(req.sessionId(), req.agentSessionId(), req.workspaceDir(), req.images().size()));
                String out = n.incrementAndGet() == 2 ? "NEEDS_CONFIRMATION: which db?" : "done";
                sink.emit(new AgentEvent(req.sessionId(), null, 0, AgentEventType.RESULT, out, Instant.now()));
            }
        };
        TaskService service = service(runner, tasks, 5);

        String a = service.create(brief("A")).id();
        awaitStatus(tasks, a, "DONE");
        String b = service.create(brief("B")).id();                 // reuses A's idle session, then pauses
        awaitStatus(tasks, b, "NEEDS_CONFIRMATION");
        String shared = calls.get(0).sessionId();
        assertThat(calls.get(1).sessionId()).isEqualTo(shared);

        service.sendMessage(a, "tester", "rework");                           // must not wait on B's reply
        awaitStatus(tasks, a, "DONE");
        assertThat(calls.get(2).sessionId()).isEqualTo(shared);

        String c = service.create(brief("C")).id();                 // the session is still reserved for B
        awaitStatus(tasks, c, "DONE");
        assertThat(calls.get(3).sessionId()).isNotEqualTo(shared);

        service.sendMessage(b, "tester", "postgres");                            // B's reply continues in the shared session
        awaitStatus(tasks, b, "DONE");
        assertThat(calls.get(4).sessionId()).isEqualTo(shared);
    }

    @Test
    void aSteeringMessageWaitingWhenTheProcessStoppedRunsAfterARestart() {
        InMemoryTaskStore tasks = new InMemoryTaskStore();
        InMemoryTaskPhaseStore phases = new InMemoryTaskPhaseStore();
        InMemoryTaskRunStateStore runStates = new InMemoryTaskRunStateStore();
        InMemoryRunStore runStore = new InMemoryRunStore();
        RecordingRunner runner = new RecordingRunner(0);
        String root = System.getProperty("java.io.tmpdir") + "/sa-test-" + UUID.randomUUID();
        TaskService first = new TaskService(tasks, phases, runStates, runStore, List.of(runner), IMAGES, root, "", "", false, 5, "tester", null, null, null, null, null);
        String a = first.create(brief("A")).id();
        awaitStatus(tasks, a, "DONE");
        // Simulate the crash window: message stored and task PENDING, but the in-memory queue is gone.
        runStore.appendMessage(new ChatMessage(UUID.randomUUID().toString(), a,
                com.superagent.core.chat.MessageRole.USER, "please continue", Instant.now()));
        tasks.save(tasks.findTask(a).orElseThrow().withStatus(com.superagent.core.task.TaskStatus.PENDING));

        new TaskService(tasks, phases, runStates, runStore, List.of(runner), IMAGES, root, "", "", false, 5, "tester", null, null, null, null, null)
                .restoreSessions(); // what each company's start does
        awaitStatus(tasks, a, "DONE");
        assertThat(runner.calls).hasSize(2);
        assertThat(runner.calls.get(1).resumeId()).isEqualTo(runner.calls.get(0).sessionId());
    }

    @Test
    void reworkOnAFinishedCodingTaskActuallyRunsTheAgent() {
        InMemoryTaskStore tasks = new InMemoryTaskStore();
        List<String> prompts = Collections.synchronizedList(new ArrayList<>());
        AgentRunner runner = new AgentRunner() {
            @Override public AgentType type() { return AgentType.CLAUDE; }
            @Override public void run(AgentRunRequest req, AgentEventSink sink, Cancellation c) {
                prompts.add(req.prompt());
                sink.emit(new AgentEvent(req.sessionId(), null, 0, AgentEventType.RESULT,
                        "## 背景\n.\n## 需求\n.\n## 技术思路\n.\n已完成，测试通过。", Instant.now()));
            }
        };
        TaskService service = service(runner, tasks);
        String id = service.create(coding("改点代码")).id();
        awaitStatus(tasks, id, "DONE");
        int phaseTurns = prompts.size();

        service.sendMessage(id, "tester", "咋没效果，需要重新编译吗");
        await().atMost(Duration.ofSeconds(5)).until(() -> prompts.size() == phaseTurns + 1);
        awaitStatus(tasks, id, "DONE");
        assertThat(prompts.get(phaseTurns)).isEqualTo("咋没效果，需要重新编译吗");
        assertThat(service.detail(id, "tester").messages()).anyMatch(m -> m.role().equals("assistant") && m.content().contains("已完成"));
    }

    /**
     * A new task is only recorded; the scheduler admits it, its model is chosen first, and when it fails on that model
     * it moves up a tier and starts over, every decision kept.
     */
    @Test
    void aTaskWaitsForTheSchedulerRunsOnTheChosenModelAndMovesUpWhenItFails() {
        InMemoryTaskStore tasks = new InMemoryTaskStore();
        List<String> models = Collections.synchronizedList(new ArrayList<>());
        AgentRunner runner = new AgentRunner() {
            @Override public AgentType type() { return AgentType.CLAUDE; }
            @Override public void run(AgentRunRequest req, AgentEventSink sink, Cancellation c) {
                models.add(req.model());
                boolean cheap = "cheap".equals(req.model());
                sink.emit(new AgentEvent(req.sessionId(), null, 0, cheap ? AgentEventType.ERROR : AgentEventType.RESULT,
                        cheap ? "not up to it" : "done well", Instant.now()));
            }
        };
        List<com.superagent.core.task.TaskModelChoice> kept = Collections.synchronizedList(new ArrayList<>());
        com.superagent.core.task.TaskModelChoiceStore store = new com.superagent.core.task.TaskModelChoiceStore() {
            @Override public void save(com.superagent.core.task.TaskModelChoice c) { kept.add(c); }
            @Override public List<com.superagent.core.task.TaskModelChoice> list(String id) {
                return kept.stream().filter(c -> c.taskId().equals(id)).toList();
            }
        };
        com.superagent.core.task.TaskModelSelector selector = new com.superagent.core.task.TaskModelSelector() {
            @Override public boolean enabled() { return true; }
            @Override public Optional<com.superagent.core.task.TaskModelChoice> choose(Task t) {
                return Optional.of(new com.superagent.core.task.TaskModelChoice(t.id(), 0, "judge", "easy", "fast", "cheap",
                        "claude", "judge-model", "- cheap\n- strong", "easy one", Instant.now()));
            }
            @Override public Optional<com.superagent.core.task.TaskModelChoice> escalate(Task t, String failure) {
                return "cheap".equals(t.model()) ? Optional.of(new com.superagent.core.task.TaskModelChoice(t.id(), 0,
                        "escalation", null, "strong", "strong", "claude", null, null, failure, Instant.now())) : Optional.empty();
            }
        };
        TaskService service = service(runner, tasks);
        service.setModelSelection(selector, store);
        service.useScheduler(() -> { });

        String id = service.create(brief("整理会议纪要")).id();
        assertThat(tasks.findTask(id).orElseThrow().status().name()).isEqualTo("PENDING");
        assertThat(models).isEmpty(); // recorded, not run

        service.awaitingAdmission().forEach(service::admit);
        await().atMost(Duration.ofSeconds(5)).until(() -> com.superagent.core.tenant.TenantContext.call("acme",
                () -> service.awaitingAdmission().size() == 1
                        && "strong".equals(tasks.findTask(id).orElseThrow().model()))); // failed on cheap, queued again one tier up
        service.awaitingAdmission().forEach(service::admit);
        awaitStatus(tasks, id, "DONE");

        assertThat(models).containsExactly("cheap", "strong");
        assertThat(service.modelChoices(id, "tester")).extracting(c -> c.by() + ":" + c.model() + "#" + c.seq())
                .containsExactly("judge:cheap#1", "escalation:strong#2");
        assertThat(service.modelChoices(id, "tester").get(1).reasoning()).contains("not up to it");
    }

    /**
     * On an employee's own computer the run is on their own sign-in: the CLI they named runs as they named it, the
     * company's tiers neither pick another nor move it to a dearer company model, and the company needs no Key for it.
     */
    @Test
    void onTheirOwnComputerTheCliTheyNamedIsNotRepickedByTheCompanysTiers() {
        InMemoryTaskStore tasks = new InMemoryTaskStore();
        List<String> models = Collections.synchronizedList(new ArrayList<>());
        AgentRunner runner = new AgentRunner() {
            @Override public AgentType type() { return AgentType.CLAUDE; }
            @Override public boolean runsOnOwnSignIn() { return true; }
            @Override public void run(AgentRunRequest req, AgentEventSink sink, Cancellation c) {
                models.add(String.valueOf(req.model()));
                // What the CLI says its own sign-in spent: not the company's money.
                sink.emit(new AgentEvent(req.sessionId(), null, 0, AgentEventType.USAGE, "1.25", Instant.now()));
                sink.emit(new AgentEvent(req.sessionId(), null, 0, AgentEventType.RESULT, "done", Instant.now()));
            }
        };
        List<com.superagent.core.task.TaskModelChoice> kept = Collections.synchronizedList(new ArrayList<>());
        com.superagent.core.task.TaskModelChoiceStore store = new com.superagent.core.task.TaskModelChoiceStore() {
            @Override public void save(com.superagent.core.task.TaskModelChoice c) { kept.add(c); }
            @Override public List<com.superagent.core.task.TaskModelChoice> list(String id) {
                return kept.stream().filter(c -> c.taskId().equals(id)).toList();
            }
        };
        AtomicInteger judged = new AtomicInteger();
        TaskService service = service(runner, tasks);
        service.setModelSelection(new com.superagent.core.task.TaskModelSelector() {
            @Override public boolean enabled() { return true; }
            @Override public Optional<com.superagent.core.task.TaskModelChoice> choose(Task t) {
                judged.incrementAndGet();
                return Optional.of(new com.superagent.core.task.TaskModelChoice(t.id(), 0, "judge", "easy", "fast", "cheap",
                        "claude", "judge-model", "- cheap", "easy one", Instant.now()));
            }
            @Override public Optional<com.superagent.core.task.TaskModelChoice> escalate(Task t, String failure) {
                return Optional.empty();
            }
        }, store);
        com.superagent.worker.hub.RunLocations places = org.mockito.Mockito.mock(com.superagent.worker.hub.RunLocations.class);
        org.mockito.Mockito.when(places.decideForTask(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any()))
                .thenReturn(com.superagent.worker.hub.RunLocations.MY_COMPUTER);
        service.setRunLocations(places);
        // The company has no Key for it: its own sign-in on that computer is what runs, so none is looked for.
        CredentialService noKeys = org.mockito.Mockito.mock(CredentialService.class);
        org.mockito.Mockito.when(noKeys.current(org.mockito.ArgumentMatchers.anyString()))
                .thenThrow(new IllegalStateException("本公司还没有配置 claude 的 API Key"));
        service.setCredentials(noKeys);
        com.superagent.worker.hub.PersonalRuns own = org.mockito.Mockito.mock(com.superagent.worker.hub.PersonalRuns.class);
        org.mockito.Mockito.when(own.ownerOf(org.mockito.ArgumentMatchers.any())).thenReturn(Optional.of("tester"));
        org.mockito.Mockito.when(own.onTheirAccount(org.mockito.ArgumentMatchers.any()))
                .thenAnswer(i -> i.getArgument(0));
        org.mockito.Mockito.when(own.note(org.mockito.ArgumentMatchers.any())).thenReturn("在 tester 的电脑上执行");
        service.setPersonalRuns(own);
        service.useScheduler(() -> { });

        String id = service.create(briefFor("整理会议纪要", "claude", null)).id();
        service.awaitingAdmission().forEach(service::admit);
        awaitStatus(tasks, id, "DONE");

        assertThat(judged).hasValue(0);
        assertThat(models).containsExactly("null"); // the CLI's own default, not the tier's "cheap"
        assertThat(service.modelChoices(id, "tester")).extracting(c -> c.by() + ":" + c.model())
                .containsExactly("user:claude 自己的默认模型");
        assertThat(java.util.Objects.requireNonNullElse(tasks.findTask(id).orElseThrow().spend(), BigDecimal.ZERO)).as("not the company's spend").isZero();

        // Set off with a company model and no CLI named (SuperAgent's stand-in): that model isn't what runs there.
        String other = service.create(briefFor("写周报", null, "strong")).id();
        assertThat(tasks.findTask(other).orElseThrow().model()).isNull();
        service.awaitingAdmission().forEach(service::admit);
        awaitStatus(tasks, other, "DONE");
        assertThat(judged).hasValue(0);
        assertThat(models).containsExactly("null", "null");
        assertThat(service.modelChoices(other, "tester").get(0).reasoning()).contains("默认的 claude");
    }

    /** A review on an employee's own computer runs there on a CLI's own sign-in: one that can, and that is there. */
    @Test
    void aReviewOnTheirOwnComputerIsOnACliThereOnItsOwnSignIn() {
        AgentRunner claude = new AgentRunner() {
            @Override public AgentType type() { return AgentType.CLAUDE; }
            @Override public boolean runsOnOwnSignIn() { return true; }
            @Override public void run(AgentRunRequest req, AgentEventSink sink, Cancellation c) { }
        };
        AgentRunner codex = new AgentRunner() {
            @Override public AgentType type() { return AgentType.CODEX; }
            @Override public boolean runsOnOwnSignIn() { return true; }
            @Override public void run(AgentRunRequest req, AgentEventSink sink, Cancellation c) { }
        };
        AgentRunner kimi = new AgentRunner() {
            @Override public AgentType type() { return AgentType.KIMI; }
            @Override public void run(AgentRunRequest req, AgentEventSink sink, Cancellation c) { }
        };
        InMemoryTaskStore tasks = new InMemoryTaskStore();
        TaskService service = new TaskService(tasks, new InMemoryTaskPhaseStore(), new InMemoryTaskRunStateStore(),
                new InMemoryRunStore(), List.of(claude, codex, kimi), IMAGES,
                System.getProperty("java.io.tmpdir") + "/sa-test-" + UUID.randomUUID(), "", "", false, 50, "tester",
                null, null, null, null, null);
        List<Set<String>> offered = Collections.synchronizedList(new ArrayList<>());
        service.setModelSelection(new com.superagent.core.task.TaskModelSelector() {
            @Override public boolean enabled() { return true; }
            @Override public Optional<com.superagent.core.task.TaskModelChoice> choose(Task t) { return Optional.empty(); }
            @Override public Optional<com.superagent.core.task.TaskModelChoice> escalate(Task t, String f) { return Optional.empty(); }
            @Override public Optional<com.superagent.core.task.TaskModelChoice> reviewer(Task t, ReviewPurpose p, Set<String> clis) {
                offered.add(clis);
                return Optional.of(new com.superagent.core.task.TaskModelChoice(t.id(), 0, "reviewer", null, null,
                        "gpt-6-luna", "codex", null, null, "another model than the doer's", Instant.now()));
            }
        }, null);
        com.superagent.worker.hub.PersonalRuns own = org.mockito.Mockito.mock(com.superagent.worker.hub.PersonalRuns.class);
        org.mockito.Mockito.when(own.ownerOf(org.mockito.ArgumentMatchers.any())).thenReturn(Optional.of("tester"));
        service.setPersonalRuns(own);
        com.superagent.worker.hub.WorkspacePlacement placement = org.mockito.Mockito.mock(com.superagent.worker.hub.WorkspacePlacement.class);
        org.mockito.Mockito.when(placement.runnersOnTheirComputer("tester")).thenReturn(List.of("codex", "kimi"));
        service.setPlacement(placement);
        Task task = new Task("t-review", "整理", "做", com.superagent.core.task.TaskSource.WEB_CHAT, null, null, null,
                com.superagent.core.task.TaskStatus.RUNNING, 0, BigDecimal.ZERO, null, AgentType.CLAUDE,
                "worker:pc:/home/tester/ws", "tester", null, Instant.now(), null, null, Instant.now(), null);

        com.superagent.core.task.TaskModelChoice review = service.harnessHost.reviewer(task).orElseThrow();

        assertThat(offered).singleElement().isEqualTo(Set.of("codex")); // claude isn't there, kimi can't on its own sign-in
        assertThat(review.cli()).isEqualTo("codex");
        assertThat(review.model()).isEqualTo("codex 自己的默认模型");
    }

    /**
     * Only Qoder on their computer, the work done on it: the review switches to another model their account lists
     * (the one they set for reviews, else the first that isn't the default), never the doer's default again.
     */
    @Test
    void aReviewOnTheSameCliOnTheirComputerSwitchesToAnotherModelTheirAccountHas() {
        AgentRunner qoder = new AgentRunner() {
            @Override public AgentType type() { return AgentType.QODER; }
            @Override public boolean runsOnOwnSignIn() { return true; }
            @Override public void run(AgentRunRequest req, AgentEventSink sink, Cancellation c) { }
        };
        TaskService service = new TaskService(new InMemoryTaskStore(), new InMemoryTaskPhaseStore(), new InMemoryTaskRunStateStore(),
                new InMemoryRunStore(), List.of(qoder), IMAGES,
                System.getProperty("java.io.tmpdir") + "/sa-test-" + UUID.randomUUID(), "", "", false, 50, "tester",
                null, null, null, null, null);
        service.setModelSelection(new com.superagent.core.task.TaskModelSelector() {
            @Override public boolean enabled() { return true; }
            @Override public Optional<com.superagent.core.task.TaskModelChoice> choose(Task t) { return Optional.empty(); }
            @Override public Optional<com.superagent.core.task.TaskModelChoice> escalate(Task t, String f) { return Optional.empty(); }
            @Override public Optional<com.superagent.core.task.TaskModelChoice> reviewer(Task t, ReviewPurpose p, Set<String> clis) {
                return Optional.of(new com.superagent.core.task.TaskModelChoice(t.id(), 0, "reviewer", null, null,
                        "qwen-company", "qoder", null, null, "the company's pick", Instant.now()));
            }
        }, null);
        com.superagent.worker.hub.PersonalRuns own = org.mockito.Mockito.mock(com.superagent.worker.hub.PersonalRuns.class);
        org.mockito.Mockito.when(own.ownerOf(org.mockito.ArgumentMatchers.any())).thenReturn(Optional.of("tester"));
        service.setPersonalRuns(own);
        com.superagent.worker.hub.WorkspacePlacement placement = org.mockito.Mockito.mock(com.superagent.worker.hub.WorkspacePlacement.class);
        org.mockito.Mockito.when(placement.runnersOnTheirComputer("tester")).thenReturn(List.of("qoder"));
        org.mockito.Mockito.when(placement.modelsOnTheirComputer("tester", "qoder"))
                .thenReturn(List.of("Auto", "Fast", "Qwen4-Max", "DeepSeek-V4-Pro"));
        service.setPlacement(placement);
        Task task = new Task("t-review-q", "整理", "做", com.superagent.core.task.TaskSource.WEB_CHAT, null, null, null,
                com.superagent.core.task.TaskStatus.RUNNING, 0, BigDecimal.ZERO, null, AgentType.QODER,
                "worker:pc:/home/tester/ws", "tester", null, Instant.now(), null, null, Instant.now(), null);

        com.superagent.core.task.TaskModelChoice review = service.harnessHost.reviewer(task).orElseThrow();
        assertThat(review.cli()).isEqualTo("qoder");
        assertThat(review.model()).as("not Auto or Fast: the doer's default").isEqualTo("Qwen4-Max");

        org.mockito.Mockito.when(placement.reviewModelOnTheirComputer("tester")).thenReturn(Optional.of("DeepSeek-V4-Pro"));
        assertThat(service.harnessHost.reviewer(task).orElseThrow().model()).as("their own pick").isEqualTo("DeepSeek-V4-Pro");

        org.mockito.Mockito.when(placement.modelsOnTheirComputer("tester", "qoder")).thenReturn(List.of());
        com.superagent.core.task.TaskModelChoice same = service.harnessHost.reviewer(task).orElseThrow();
        assertThat(same.model()).as("nothing listed: its default").isEqualTo("qoder 自己的默认模型");
        assertThat(same.reasoning()).as("said plainly").contains("评审和开发是同一个模型");
    }

    /** Reviews that keep failing are counted from the end, and the next review sees why it is being strengthened. */
    @Test
    void aTaskSentBackFromReviewTwiceAsksForAStrongerReviewerNextRound() {
        InMemoryTaskPhaseStore phases = new InMemoryTaskPhaseStore();
        TaskService service = new TaskService(new InMemoryTaskStore(), phases, new InMemoryTaskRunStateStore(),
                new InMemoryRunStore(), List.of(), IMAGES,
                System.getProperty("java.io.tmpdir") + "/sa-test-" + UUID.randomUUID(), "", "", false, 50, "tester",
                null, null, null, null, null);
        List<com.superagent.core.task.TaskModelSelector.ReviewSignal> seen = Collections.synchronizedList(new ArrayList<>());
        service.setModelSelection(new com.superagent.core.task.TaskModelSelector() {
            @Override public boolean enabled() { return true; }
            @Override public Optional<com.superagent.core.task.TaskModelChoice> choose(Task t) { return Optional.empty(); }
            @Override public Optional<com.superagent.core.task.TaskModelChoice> escalate(Task t, String f) { return Optional.empty(); }
            @Override public Optional<com.superagent.core.task.TaskModelChoice> reviewer(Task t, ReviewPurpose p, Set<String> clis) {
                return reviewer(t, p, clis, com.superagent.core.task.TaskModelSelector.ReviewSignal.NONE);
            }
            @Override public Optional<com.superagent.core.task.TaskModelChoice> reviewer(Task t, ReviewPurpose p, Set<String> clis,
                    com.superagent.core.task.TaskModelSelector.ReviewSignal review) {
                seen.add(review);
                return Optional.of(new com.superagent.core.task.TaskModelChoice(t.id(), 0, "reviewer", null, null,
                        "gpt-6-luna", "claude", null, null, "reviewer", Instant.now()));
            }
        }, null);
        Task task = new Task("t-reject", "整理", "做", TaskSource.WEB_CHAT, null, null, null, TaskStatus.RUNNING, 0,
                BigDecimal.ZERO, null, AgentType.CLAUDE, null, "tester", null, Instant.now(), null, null, Instant.now(), null);
        HarnessState state = new HarnessState();
        state.reviews = new ArrayList<>(List.of(reviewRound(1, false, 1), reviewRound(2, false, 2)));
        phases.save(task.id(), state.toJson());

        service.harnessHost.reviewer(task).orElseThrow();

        assertThat(seen).singleElement().isEqualTo(
                new com.superagent.core.task.TaskModelSelector.ReviewSignal(2, 2));
    }

    @Test
    void reviewSignalCountsOnlyTheFailedReviewsAtTheEnd() {
        assertThat(TaskService.reviewSignal(null).escalate()).isFalse();
        HarnessState empty = new HarnessState();
        assertThat(TaskService.reviewSignal(empty)).isEqualTo(
                new com.superagent.core.task.TaskModelSelector.ReviewSignal(0, 0));

        // A passed review in between breaks the run; only what came after it counts.
        HarnessState mixed = new HarnessState();
        mixed.reviews = new ArrayList<>(List.of(reviewRound(1, false, 2), reviewRound(2, true, 0), reviewRound(3, false, 1)));
        assertThat(TaskService.reviewSignal(mixed)).isEqualTo(
                new com.superagent.core.task.TaskModelSelector.ReviewSignal(1, 1));
        assertThat(TaskService.reviewSignal(mixed).escalate()).isFalse();

        HarnessState twice = new HarnessState();
        twice.reviews = new ArrayList<>(List.of(reviewRound(1, false, 1), reviewRound(2, false, 0)));
        assertThat(TaskService.reviewSignal(twice)).isEqualTo(
                new com.superagent.core.task.TaskModelSelector.ReviewSignal(2, 0));
        assertThat(TaskService.reviewSignal(twice).escalate()).isTrue();

        // A review that passed at the end: nothing to strengthen.
        HarnessState passed = new HarnessState();
        passed.reviews = new ArrayList<>(List.of(reviewRound(1, false, 3), reviewRound(2, true, 0)));
        assertThat(TaskService.reviewSignal(passed)).isEqualTo(
                new com.superagent.core.task.TaskModelSelector.ReviewSignal(0, 0));
    }

    private static HarnessState.ReviewRound reviewRound(int round, boolean passed, int blocking) {
        return new HarnessState.ReviewRound(round, "review", Instant.now(), "m", passed ? "PASS" : "FAIL", passed,
                blocking, List.of(), List.of(), List.of(), false);
    }

    /** The company's pick is the doer's own CLI, another is on their computer: the review goes to that one. */
    @Test
    void aReviewOnTheirComputerGoesToAnotherCliThanTheDoersWhenOneIsThere() {
        AgentRunner claude = new AgentRunner() {
            @Override public AgentType type() { return AgentType.CLAUDE; }
            @Override public boolean runsOnOwnSignIn() { return true; }
            @Override public void run(AgentRunRequest req, AgentEventSink sink, Cancellation c) { }
        };
        AgentRunner codex = new AgentRunner() {
            @Override public AgentType type() { return AgentType.CODEX; }
            @Override public boolean runsOnOwnSignIn() { return true; }
            @Override public void run(AgentRunRequest req, AgentEventSink sink, Cancellation c) { }
        };
        TaskService service = new TaskService(new InMemoryTaskStore(), new InMemoryTaskPhaseStore(), new InMemoryTaskRunStateStore(),
                new InMemoryRunStore(), List.of(claude, codex), IMAGES,
                System.getProperty("java.io.tmpdir") + "/sa-test-" + UUID.randomUUID(), "", "", false, 50, "tester",
                null, null, null, null, null);
        service.setModelSelection(new com.superagent.core.task.TaskModelSelector() {
            @Override public boolean enabled() { return true; }
            @Override public Optional<com.superagent.core.task.TaskModelChoice> choose(Task t) { return Optional.empty(); }
            @Override public Optional<com.superagent.core.task.TaskModelChoice> escalate(Task t, String f) { return Optional.empty(); }
            @Override public Optional<com.superagent.core.task.TaskModelChoice> reviewer(Task t, ReviewPurpose p, Set<String> clis) {
                return Optional.of(new com.superagent.core.task.TaskModelChoice(t.id(), 0, "reviewer", null, null,
                        "sonnet", "claude", null, null, "the company's cheaper Claude", Instant.now()));
            }
        }, null);
        com.superagent.worker.hub.PersonalRuns own = org.mockito.Mockito.mock(com.superagent.worker.hub.PersonalRuns.class);
        org.mockito.Mockito.when(own.ownerOf(org.mockito.ArgumentMatchers.any())).thenReturn(Optional.of("tester"));
        service.setPersonalRuns(own);
        com.superagent.worker.hub.WorkspacePlacement placement = org.mockito.Mockito.mock(com.superagent.worker.hub.WorkspacePlacement.class);
        org.mockito.Mockito.when(placement.runnersOnTheirComputer("tester")).thenReturn(List.of("claude", "codex"));
        service.setPlacement(placement);
        Task task = new Task("t-review-c", "整理", "做", com.superagent.core.task.TaskSource.WEB_CHAT, null, null, null,
                com.superagent.core.task.TaskStatus.RUNNING, 0, BigDecimal.ZERO, null, AgentType.CLAUDE,
                "worker:pc:/home/tester/ws", "tester", null, Instant.now(), null, null, Instant.now(), null);

        com.superagent.core.task.TaskModelChoice review = service.harnessHost.reviewer(task).orElseThrow();

        assertThat(review.cli()).isEqualTo("codex");
        assertThat(review.model()).isEqualTo("codex 自己的默认模型");
        assertThat(review.reasoning()).contains("开发用的是 claude");
    }

    /**
     * A harness that stops on something only the user can fix waits on them: no stronger model, no watchdog retry, and
     * saying "continue" with nothing changed neither logs nor notifies again. A failure that isn't the model's doesn't
     * move it up either.
     */
    @Test
    void aStopOnWhatOnlyTheUserCanFixIsNeitherEscalatedNorRetriedNorRepeated() {
        InMemoryTaskStore tasks = new InMemoryTaskStore();
        InMemoryRunStore runStore = new InMemoryRunStore();
        List<String> ran = Collections.synchronizedList(new ArrayList<>());
        AgentRunner runner = new AgentRunner() {
            @Override public AgentType type() { return AgentType.CLAUDE; }
            @Override public void run(AgentRunRequest req, AgentEventSink sink, Cancellation c) { ran.add(req.prompt()); }
        };
        List<com.superagent.core.notice.NoticeEvents.TaskStatusChanged> notices = Collections.synchronizedList(new ArrayList<>());
        TaskService service = new TaskService(tasks, new InMemoryTaskPhaseStore(), new InMemoryTaskRunStateStore(), runStore,
                List.of(runner), IMAGES, System.getProperty("java.io.tmpdir") + "/sa-test-" + UUID.randomUUID(), "", "", false, 50,
                "tester", null, null, null, e -> {
                    if (e instanceof com.superagent.core.notice.NoticeEvents.TaskStatusChanged c) {
                        notices.add(c);
                    }
                }, null);
        List<com.superagent.core.task.TaskModelChoice> kept = Collections.synchronizedList(new ArrayList<>());
        AtomicInteger escalations = new AtomicInteger();
        service.setModelSelection(new com.superagent.core.task.TaskModelSelector() {
            @Override public boolean enabled() { return true; }
            @Override public Optional<com.superagent.core.task.TaskModelChoice> choose(Task t) {
                return Optional.of(new com.superagent.core.task.TaskModelChoice(t.id(), 0, "judge", "easy", "fast", "cheap",
                        "claude", "judge-model", "- cheap", "easy one", Instant.now()));
            }
            @Override public Optional<com.superagent.core.task.TaskModelChoice> escalate(Task t, String failure) {
                escalations.incrementAndGet();
                return Optional.of(new com.superagent.core.task.TaskModelChoice(t.id(), 0, "escalation", null, "strong",
                        "strong", "claude", null, null, failure, Instant.now()));
            }
        }, new com.superagent.core.task.TaskModelChoiceStore() {
            @Override public void save(com.superagent.core.task.TaskModelChoice c) { kept.add(c); }
            @Override public List<com.superagent.core.task.TaskModelChoice> list(String id) {
                return kept.stream().filter(c -> c.taskId().equals(id)).toList();
            }
        });
        service.setHarnesses(List.of(new com.superagent.plugin.api.TaskHarness() {
            @Override public String kind() { return "general"; }
            @Override public com.superagent.plugin.api.HarnessState start(Task task, String delivery) {
                var s = new com.superagent.plugin.api.HarnessState();
                s.harness = "general";
                s.steps = new ArrayList<>(List.of(new com.superagent.plugin.api.HarnessState.Step("listen", "听写")));
                return s;
            }
            @Override public void drive(com.superagent.plugin.api.HarnessRun run) {
                var step = run.state().current();
                if ("坏了".equals(run.reply())) {
                    run.fail(step, "听写服务出错", false);
                    return;
                }
                run.quietIfAskedAgain(step);
                run.begin(step);
                run.note("同时听写：whisper-1");
                run.waitFor(step, "音频超过 24 MB，服务器没有 ffmpeg");
            }
        }));

        String id = service.create(brief("字幕")).id();
        awaitStatus(tasks, id, "NEEDS_CONFIRMATION");
        service.recover(id); // what the watchdog would do: nothing, it isn't failed
        assertThat(tasks.findTask(id).orElseThrow().status().name()).isEqualTo("NEEDS_CONFIRMATION");

        service.sendMessage(id, "tester", "继续");
        await().atMost(Duration.ofSeconds(5)).until(() -> notices.stream().filter(n -> n.status().equals("needs_confirmation")).count() == 2);
        awaitStatus(tasks, id, "NEEDS_CONFIRMATION");

        assertThat(notices).filteredOn(n -> n.status().equals("needs_confirmation"))
                .extracting(com.superagent.core.notice.NoticeEvents.TaskStatusChanged::repeated).containsExactly(false, true);
        List<String> log = runStore.listEvents(id).stream().map(AgentEvent::payload).toList();
        assertThat(log).filteredOn(l -> l.contains("ffmpeg")).hasSize(2); // asked, then answered to the reply
        assertThat(log).filteredOn(l -> l.contains("还是没成功")).hasSize(1);
        assertThat(log).filteredOn(l -> l.contains("同时听写")).hasSize(1);
        assertThat(log).filteredOn(l -> l.contains("── 听写")).hasSize(1);

        service.sendMessage(id, "tester", "坏了");
        awaitStatus(tasks, id, "ERROR");
        assertThat(escalations).hasValue(0);
        assertThat(kept).noneMatch(c -> c.by().equals("escalation"));
        assertThat(ran).isEmpty(); // the harness never needed the task's model
    }

    @Test
    void withTiersOffATaskSaysWhyItRunsOnItsModel() {
        InMemoryTaskStore tasks = new InMemoryTaskStore();
        List<com.superagent.core.task.TaskModelChoice> kept = Collections.synchronizedList(new ArrayList<>());
        com.superagent.core.task.TaskModelChoiceStore store = new com.superagent.core.task.TaskModelChoiceStore() {
            @Override public void save(com.superagent.core.task.TaskModelChoice c) { kept.add(c); }
            @Override public List<com.superagent.core.task.TaskModelChoice> list(String id) {
                return kept.stream().filter(c -> c.taskId().equals(id)).toList();
            }
        };
        AgentRunner runner = new AgentRunner() {
            @Override public AgentType type() { return AgentType.CLAUDE; }
            @Override public void run(AgentRunRequest req, AgentEventSink sink, Cancellation c) {
                sink.emit(new AgentEvent(req.sessionId(), null, 0, AgentEventType.RESULT, "ok", Instant.now()));
            }
        };
        TaskService service = service(runner, tasks);
        service.setModelSelection(null, store);
        service.useScheduler(() -> { });

        String id = service.create(new CreateTaskRequest("整理纪要", "x", null, null, null, null, "claude-opus-5-5", null, null)).id();
        assertThat(service.modelChoices(id, "tester")).singleElement().satisfies(c -> {
            assertThat(c.by()).isEqualTo("default");
            assertThat(c.model()).isEqualTo("claude-opus-5-5");
            assertThat(c.reasoning()).contains("没有开启模型分档", "指定了 claude-opus-5-5");
        });
    }

    @Test
    void aTaskRecordsWhereItsTimeWent() {
        InMemoryTaskStore tasks = new InMemoryTaskStore();
        List<com.superagent.core.timing.TurnTiming> kept = Collections.synchronizedList(new ArrayList<>());
        AgentRunner runner = new AgentRunner() {
            @Override public AgentType type() { return AgentType.CLAUDE; }
            @Override public void run(AgentRunRequest req, AgentEventSink sink, Cancellation c) {
                sink.emit(new AgentEvent(req.sessionId(), null, 0, AgentEventType.SYSTEM, "sid", Instant.now()));
                sink.emit(new AgentEvent(req.sessionId(), null, 1, AgentEventType.TOOL_USE, "Bash", Instant.now()));
                sink.emit(new AgentEvent(req.sessionId(), null, 2, AgentEventType.TOOL_RESULT, "ok", Instant.now()));
                sink.emit(new AgentEvent(req.sessionId(), null, 3, AgentEventType.RESULT, "done", Instant.now()));
            }
        };
        TaskService service = service(runner, tasks);
        service.setTimings(new com.superagent.core.timing.TurnTimingStore() {
            @Override public void save(com.superagent.core.timing.TurnTiming t) { kept.add(t); }
            @Override public List<com.superagent.core.timing.TurnTiming> forSessions(java.util.Collection<String> ids) {
                return kept.stream().filter(t -> ids.contains(t.sessionId())).toList();
            }
        });
        String id = service.create(brief("整理会议纪要")).id();
        awaitStatus(tasks, id, "DONE");

        var timing = service.timing(id, "tester");
        assertThat(timing.open()).isFalse();
        assertThat(timing.segments()).filteredOn(s -> s.kind().equals("turn")).singleElement().satisfies(s -> {
            assertThat(s.turn().attempts()).isEqualTo(1);
            assertThat(s.turn().tools()).extracting(com.superagent.api.timing.TurnTimingDto.Tool::name).containsExactly("Bash");
        });
    }

    // --- complex tasks, follow-ups, tags ---

    private static final class InMemoryLinks implements com.superagent.core.task.TaskLinkStore {
        private final List<com.superagent.core.task.TaskLink> rows = Collections.synchronizedList(new ArrayList<>());
        @Override public void save(com.superagent.core.task.TaskLink l) { rows.add(l); }
        @Override public Optional<com.superagent.core.task.TaskLink> find(String id) {
            synchronized (rows) { return rows.stream().filter(l -> l.taskId().equals(id)).findFirst(); }
        }
        @Override public List<com.superagent.core.task.TaskLink> all() { synchronized (rows) { return new ArrayList<>(rows); } }
    }

    private static final class InMemoryTags implements com.superagent.core.task.TaskTagStore {
        private final Map<String, List<String>> rows = new java.util.concurrent.ConcurrentHashMap<>();
        @Override public void set(String id, List<String> tags) { rows.put(id, tags); }
        @Override public List<String> tags(String id) { return rows.getOrDefault(id, List.of()); }
        @Override public Map<String, List<String>> all() { return Map.copyOf(rows); }
    }

    /** What the scheduler thread does: sum up finished complex tasks, admit what may start. */
    private static Thread schedulerLoop(TaskService service) {
        service.useScheduler(() -> { });
        Thread t = new Thread(com.superagent.core.tenant.TenantContext.wrap(() -> {
            while (!Thread.currentThread().isInterrupted()) {
                service.sumUpFinished();
                service.awaitingAdmission().forEach(service::admit);
                try { Thread.sleep(20); } catch (InterruptedException e) { return; }
            }
        }));
        t.setDaemon(true);
        t.start();
        return t;
    }

    private static void reply(AgentRunRequest req, AgentEventSink sink, String text) {
        sink.emit(new AgentEvent(req.sessionId(), null, 0, AgentEventType.RESULT, text, Instant.now()));
    }

    @Test
    void aComplexTaskHandsOutSubtasksRunsThemSideBySideAndSumsThemUp() {
        InMemoryTaskStore tasks = new InMemoryTaskStore();
        java.util.concurrent.atomic.AtomicReference<TaskService> svc = new java.util.concurrent.atomic.AtomicReference<>();
        java.util.concurrent.atomic.AtomicReference<String> parentId = new java.util.concurrent.atomic.AtomicReference<>();
        AtomicInteger running = new AtomicInteger();
        AtomicInteger most = new AtomicInteger();
        List<String> summaries = Collections.synchronizedList(new ArrayList<>());
        AgentRunner runner = new AgentRunner() {
            @Override public AgentType type() { return AgentType.CLAUDE; }
            @Override public void run(AgentRunRequest req, AgentEventSink sink, Cancellation c) {
                String p = req.prompt();
                if (p.contains("## 这一轮：拆分")) {
                    for (int i = 1; i <= 7; i++) {
                        String kid = svc.get().createSubtask(parentId.get(), "tester", "第 " + i + " 块", "调研第 " + i + " 块").id();
                        // The clock is set back after this (NTP, a VM resuming): the subtasks look newer than the
                        // summary that follows them, which must still run once, not again and again.
                        Task k = tasks.findTask(kid).orElseThrow();
                        tasks.save(new Task(k.id(), k.title(), k.brief(), k.source(), k.repo(), k.branch(), k.flow(),
                                k.status(), k.progress(), k.spend(), k.model(), k.agentType(), k.workspaceDir(), k.createdBy(),
                                k.error(), k.createdAt().plus(Duration.ofHours(1)), k.startedAt(), k.finishedAt(),
                                k.updatedAt(), k.tier()));
                    }
                    reply(req, sink, "计划：分 7 块同时调研");
                } else if (p.startsWith(com.superagent.task.plugin.DemoSplit.MARK)) {
                    summaries.add(p);
                    reply(req, sink, "最终结论：7 块都齐了");
                } else {
                    most.accumulateAndGet(running.incrementAndGet(), Math::max);
                    try { Thread.sleep(150); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                    running.decrementAndGet();
                    String which = p.substring(p.indexOf("调研第 ")).lines().findFirst().orElse("");
                    reply(req, sink, "结果：" + which + " 查到了");
                }
            }
        };
        TaskService service = service(runner, tasks);
        service.setLinks(new InMemoryLinks());
        svc.set(service);
        service.useScheduler(() -> { }); // recorded, not run: it starts once its id is known to the runner
        String id = service.create(new CreateTaskRequest("市场全景调研", "分头调研 7 个细分市场，再汇总", null, null, null,
                null, null, null, "complex")).id();
        parentId.set(id);
        Thread loop = schedulerLoop(service);
        try {
            await().atMost(Duration.ofSeconds(15)).until(() -> tasks.findTask(id).orElseThrow().status().name().equals("DONE"));

            assertThat(most.get()).isBetween(2, 5); // side by side, never more than the default limit of 5
            assertThat(summaries).singleElement().satisfies(sum -> {
                assertThat(sum).contains("7 个子任务");
                for (int i = 1; i <= 7; i++) {
                    assertThat(sum).contains("结果：调研第 " + i + " 块 查到了");
                }
            });
            assertThat(service.lastAnswer(id)).isEqualTo("最终结论：7 块都齐了");
            // The list shows the complex task; its subtasks sit under it.
            assertThat(service.list("tester")).singleElement().satisfies(t -> {
                assertThat(t.id()).isEqualTo(id);
                assertThat(t.subtasks()).isEqualTo(7);
                assertThat(t.subtasksFinished()).isEqualTo(7);
            });
            var rel = service.relations(id, "tester");
            assertThat(rel.subtasks()).hasSize(7).allSatisfy(k -> assertThat(k.parentId()).isEqualTo(id));
            assertThat(service.subtaskRoom(id)).isEqualTo(3); // 10 by default, 7 used
            assertThatThrownBy(() -> service.createSubtask(rel.subtasks().get(0).id(), "tester", "x", "y"))
                    .hasMessageContaining("不能拆子任务"); // one level only
        } finally {
            loop.interrupt();
        }
    }

    /** A scripted agent for the general flow: the checklist, the work, and the independent checker's verdict. */
    private static boolean generalTurn(AgentRunRequest req, AgentEventSink sink, List<String> checked) {
        String p = req.prompt();
        if (p.startsWith("你是独立检查员")) {
            // It only judges: read-only tools, nothing that could change the work, no MCP or connectors.
            assertThat(req.allowedTools()).isEqualTo(TaskService.READ_ONLY_TOOLS);
            assertThat(req.skipPermissions()).isFalse();
            assertThat(req.mcpConfig()).isNull();
            checked.add(req.sessionId());
            reply(req, sink, "1. ✅ 有结论\nVERDICT: PASS");
        } else if (p.contains("可以逐条核对的清单")) {
            reply(req, sink, "## 交付物\n- 结论 | 回复\n\n## 验收标准\n1. 给出结论\n");
        } else if (p.contains("清单定好了")) {
            reply(req, sink, "结果：查到了");
        } else {
            return false;
        }
        return true;
    }

    @Test
    void aBriefsMaterialsAreTheFilesItNames() {
        String a = "11111111-1111-1111-1111-111111111111", b = "22222222-2222-2222-2222-222222222222";
        assertThat(TaskService.materials("资料：\n→ 文件 " + a + "（文档 A.md）\n→ 文件 " + b + "（文档 B.md）"))
                .containsExactly(Map.entry(a, "文档 A.md"), Map.entry(b, "文档 B.md"));
    }

    @Test
    void aLinkThatFailedOnceAndWasReadLaterCountsAsRead() {
        java.util.function.BiFunction<Integer, String, AgentEvent> result = (i, text) ->
                new AgentEvent("t", null, i, AgentEventType.TOOL_RESULT, text, Instant.now());
        List<AgentEvent> events = List.of(
                result.apply(0, "读不到 https://a.example/doc/：读取超时。稍后再试"),
                result.apply(1, "读不到 https://b.example/x：没有权限"),
                result.apply(2, "《文档 A》\n来源：https://a.example/doc\n读取方式：公开内容，未登录\n以下是内容…"));
        assertThat(TaskService.unreadableLinks(events)).containsExactly("https://b.example/x");
        // Read first, failing after: its last read failed.
        assertThat(TaskService.unreadableLinks(List.of(events.get(2), result.apply(3, "读不到 https://a.example/doc：超时"))))
                .containsExactly("https://a.example/doc");
    }

    @Test
    void aComplexTasksSubtasksAreEachCheckedAndSoIsItsConclusion() {
        InMemoryTaskStore tasks = new InMemoryTaskStore();
        InMemoryTaskPhaseStore phases = new InMemoryTaskPhaseStore();
        java.util.concurrent.atomic.AtomicReference<TaskService> svc = new java.util.concurrent.atomic.AtomicReference<>();
        java.util.concurrent.atomic.AtomicReference<String> parentId = new java.util.concurrent.atomic.AtomicReference<>();
        List<String> checked = Collections.synchronizedList(new ArrayList<>());
        AgentRunner runner = new AgentRunner() {
            @Override public AgentType type() { return AgentType.CLAUDE; }
            @Override public void run(AgentRunRequest req, AgentEventSink sink, Cancellation c) {
                if (generalTurn(req, sink, checked)) {
                    return;
                }
                if (req.prompt().contains("## 这一轮：拆分")) {
                    svc.get().createSubtask(parentId.get(), "tester", "第 1 块", "调研第 1 块");
                    svc.get().createSubtask(parentId.get(), "tester", "第 2 块", "调研第 2 块");
                    reply(req, sink, "计划：分 2 块");
                } else {
                    reply(req, sink, "最终结论：2 块都齐了");
                }
            }
        };
        TaskService service = service(runner, tasks, phases, 50);
        service.setLinks(new InMemoryLinks());
        service.setHarnesses(List.of(new com.superagent.task.harness.general.GeneralHarness()));
        svc.set(service);
        service.useScheduler(() -> { }); // recorded, not run: it starts once its id is known to the runner
        String id = service.create(new CreateTaskRequest("两块调研", "分头调研两块，再汇总出结论", null, null, null,
                null, null, null, "complex")).id();
        parentId.set(id);
        Thread loop = schedulerLoop(service);
        try {
            await().atMost(Duration.ofSeconds(15)).until(() -> tasks.findTask(id).orElseThrow().status().name().equals("DONE"));

            List<String> kids = service.relations(id, "tester").subtasks().stream().map(k -> k.id()).toList();
            assertThat(kids).hasSize(2).allSatisfy(k -> {
                var h = service.detail(k, "tester").harness();
                assertThat(h.harness()).isEqualTo("general");
                assertThat(h.general().checks()).singleElement().satisfies(c -> assertThat(c.passed()).isTrue());
            });
            var parent = service.detail(id, "tester").harness();
            assertThat(parent.harness()).isEqualTo("complex");
            assertThat(parent.general().checks()).singleElement().satisfies(c -> assertThat(c.verdict()).isEqualTo("PASS"));
            assertThat(checked).hasSize(3).doesNotHaveDuplicates(); // each check in a conversation of its own
            assertThat(service.lastAnswer(id)).isEqualTo("最终结论：2 块都齐了");
        } finally {
            loop.interrupt();
        }
    }

    @Test
    void aWorkTypeTaskRunsItsStepsWaitsForTheConfirmationAndIsReviewedBeforeItIsDelivered() {
        String text = """
                ---
                worktype: demo
                acceptance:
                  - 给出了三个方案
                steps:
                  - key: goal
                    name: 确定目标
                    do: confirm
                  - key: survey
                    name: 业界调研
                    do: work
                  - key: review
                    name: Review
                    do: review
                ---
                ## 确定目标
                问清楚目标。
                ## 业界调研
                找三个方案。
                """;
        // The work type comes from its text here (in the app, from the skills the creator can see).
        com.superagent.task.harness.worktype.WorkTypeHarness harness = new com.superagent.task.harness.worktype.WorkTypeHarness() {
            @Override
            public com.superagent.plugin.api.HarnessState start(com.superagent.core.task.Task task, String delivery, String genre) {
                assertThat(genre).isEqualTo("演示");
                return com.superagent.task.harness.worktype.WorkTypeTestStates.of(text, genre);
            }
        };
        InMemoryTaskStore tasks = new InMemoryTaskStore();
        List<String> prompts = Collections.synchronizedList(new ArrayList<>());
        AgentRunner runner = new AgentRunner() {
            @Override public AgentType type() { return AgentType.CLAUDE; }
            @Override public void run(AgentRunRequest req, AgentEventSink sink, Cancellation c) {
                prompts.add(req.prompt());
                String p = req.prompt();
                reply(req, sink, p.startsWith("你是独立检查员") ? "1. ✅ 甲、乙、丙三个方案都在\nVERDICT: PASS"
                        : p.contains("第 1 步：确定目标") ? "目标：选一个缓存方案。" : "调研好了：甲、乙、丙。");
            }
        };
        TaskService service = service(runner, tasks, new InMemoryTaskPhaseStore(), 50);
        service.setHarnesses(List.of(harness));
        Thread loop = schedulerLoop(service);
        try {
            String id = service.create(new CreateTaskRequest("选缓存方案", "比较几种缓存方案", null, null, null, null, null, null,
                    "worktype", null, null, null, List.of(), "演示")).id();
            await().atMost(Duration.ofSeconds(15)).until(() -> tasks.findTask(id).orElseThrow().status().name().equals("NEEDS_CONFIRMATION"));
            assertThat(tasks.findTask(id).orElseThrow().flow()).isEqualTo("worktype");
            var waiting = service.detail(id, "tester").harness();
            assertThat(waiting.steps()).extracting(com.superagent.api.task.HarnessDto.Step::name)
                    .containsExactly("确定目标", "业界调研", "Review", "交付");
            assertThat(waiting.steps().get(0).status()).isEqualTo("waiting");

            service.sendMessage(id, "tester", "确认");
            await().atMost(Duration.ofSeconds(15)).until(() -> tasks.findTask(id).orElseThrow().status().name().equals("DONE"));
            var done = service.detail(id, "tester").harness();
            assertThat(done.general().checks()).singleElement().satisfies(c -> assertThat(c.verdict()).isEqualTo("PASS"));
            assertThat(done.criteria()).allSatisfy(c -> assertThat(c.met()).isTrue());
            assertThat(prompts).anyMatch(p -> p.contains("工作类型「演示」") && p.contains("问清楚目标"))
                    .anyMatch(p -> p.contains("第 2 步：业界调研") && p.contains("找三个方案"));
        } finally {
            loop.interrupt();
        }
    }

    @Test
    void aComplexTaskFromBeforeTheCheckIsSummedUpAsItWas() {
        InMemoryTaskStore tasks = new InMemoryTaskStore();
        java.util.concurrent.atomic.AtomicReference<TaskService> svc = new java.util.concurrent.atomic.AtomicReference<>();
        java.util.concurrent.atomic.AtomicReference<String> parentId = new java.util.concurrent.atomic.AtomicReference<>();
        List<String> checked = Collections.synchronizedList(new ArrayList<>());
        AgentRunner runner = new AgentRunner() {
            @Override public AgentType type() { return AgentType.CLAUDE; }
            @Override public void run(AgentRunRequest req, AgentEventSink sink, Cancellation c) {
                if (generalTurn(req, sink, checked)) {
                    return;
                }
                if (req.prompt().contains("## 这一轮：拆分")) {
                    svc.get().createSubtask(parentId.get(), "tester", "第 1 块", "调研第 1 块");
                    reply(req, sink, "计划：1 块");
                } else {
                    reply(req, sink, "最终结论：齐了");
                }
            }
        };
        TaskService service = service(runner, tasks);
        service.setLinks(new InMemoryLinks());
        svc.set(service);
        service.useScheduler(() -> { }); // recorded, not run yet
        String id = service.create(new CreateTaskRequest("旧复杂任务", "调研再汇总", null, null, null,
                null, null, null, "complex")).id();
        parentId.set(id);
        service.setHarnesses(List.of(new com.superagent.task.harness.general.GeneralHarness())); // the new version starts
        Thread loop = schedulerLoop(service);
        try {
            await().atMost(Duration.ofSeconds(15)).until(() -> tasks.findTask(id).orElseThrow().status().name().equals("DONE"));
            assertThat(service.detail(id, "tester").harness()).isNull();
            assertThat(service.lastAnswer(id)).isEqualTo("最终结论：齐了");
            assertThat(checked).hasSize(1); // its new subtask is checked; its conclusion isn't
        } finally {
            loop.interrupt();
        }
    }

    @Test
    void aNewGeneralTaskRunsTheFourStepsWhileOneFromBeforeKeepsItsSinglePassAndPage() {
        InMemoryTaskStore tasks = new InMemoryTaskStore();
        InMemoryTaskPhaseStore phases = new InMemoryTaskPhaseStore();
        List<String> checked = Collections.synchronizedList(new ArrayList<>());
        AgentRunner runner = new AgentRunner() {
            @Override public AgentType type() { return AgentType.CLAUDE; }
            @Override public void run(AgentRunRequest req, AgentEventSink sink, Cancellation c) {
                if (!generalTurn(req, sink, checked)) {
                    reply(req, sink, "交付完成：单轮执行。");
                }
            }
        };
        TaskService service = service(runner, tasks, phases, 50); // no general harness yet
        String old = service.create(brief("Old task")).id();
        await().atMost(Duration.ofSeconds(5)).until(() -> tasks.findTask(old).orElseThrow().status().name().equals("DONE"));

        service.setHarnesses(List.of(new com.superagent.task.harness.general.GeneralHarness()));
        TaskDetailDto oldPage = service.detail(old, "tester");
        assertThat(oldPage.harness()).isNull();
        assertThat(oldPage.phases()).isEmpty();
        assertThat(oldPage.events()).isNotEmpty();

        String id = service.create(brief("New task")).id();
        await().atMost(Duration.ofSeconds(5)).until(() -> tasks.findTask(id).orElseThrow().status().name().equals("DONE"));
        var h = service.detail(id, "tester").harness();
        assertThat(h.steps()).extracting(com.superagent.api.task.HarnessDto.Step::status).containsOnly("done");
        assertThat(h.criteria()).singleElement().satisfies(c -> assertThat(c.met()).isTrue());
        assertThat(h.general().reply()).isEqualTo("结果：查到了"); // the agent's own summary, not the checker's verdict
        assertThat(checked).hasSize(1);
        assertThat(service.lastAnswer(id)).contains("结果：查到了", "独立检查 PASS");
    }

    @Test
    void aSubtaskThatKeepsFailingIsRetriedThenReplacedAndTheConclusionNamesTheGap() {
        InMemoryTaskStore tasks = new InMemoryTaskStore();
        java.util.concurrent.atomic.AtomicReference<TaskService> svc = new java.util.concurrent.atomic.AtomicReference<>();
        java.util.concurrent.atomic.AtomicReference<String> parentId = new java.util.concurrent.atomic.AtomicReference<>();
        List<String> summaries = Collections.synchronizedList(new ArrayList<>());
        AgentRunner runner = new AgentRunner() {
            @Override public AgentType type() { return AgentType.CLAUDE; }
            @Override public void run(AgentRunRequest req, AgentEventSink sink, Cancellation c) {
                String p = req.prompt();
                if (p.contains("## 这一轮：拆分")) {
                    svc.get().createSubtask(parentId.get(), "tester", "好的一块", "调研能查到的");
                    svc.get().createSubtask(parentId.get(), "tester", "坏的一块", "调研查不到的");
                    reply(req, sink, "计划：两块");
                } else if (p.startsWith(com.superagent.task.plugin.DemoSplit.MARK)) {
                    summaries.add(p);
                    if (summaries.size() == 1) {
                        svc.get().createSubtask(parentId.get(), "tester", "补派", "换个办法调研");
                        reply(req, sink, "补派了一个");
                    } else {
                        reply(req, sink, "结论：齐了，第一次失败的那块已由补派补上");
                    }
                } else if (p.contains("调研查不到的") || p.startsWith("服务刚恢复") || p.startsWith("上一个会话")) {
                    sink.emit(new AgentEvent(req.sessionId(), null, 0, AgentEventType.ERROR, "查不到", Instant.now()));
                } else {
                    reply(req, sink, "查到了");
                }
            }
        };
        TaskService service = service(runner, tasks);
        service.setLinks(new InMemoryLinks());
        svc.set(service);
        service.useScheduler(() -> { }); // recorded, not run: it starts once its id is known to the runner
        String id = service.create(new CreateTaskRequest("两块调研", "分两块", null, null, null, null, null, null,
                "complex")).id();
        parentId.set(id);
        Thread loop = schedulerLoop(service);
        try {
            await().atMost(Duration.ofSeconds(10)).until(() -> service.children(id).size() == 2);
            Task bad = service.children(id).get(1);
            // What the watchdog does: retry the failed subtask until its retries run out.
            await().atMost(Duration.ofSeconds(30)).until(() -> {
                Task now = tasks.findTask(bad.id()).orElseThrow();
                if (service.finished(now)) {
                    return true;
                }
                if (now.status().name().equals("ERROR")) { // awaitility polls on its own thread
                    com.superagent.core.tenant.TenantContext.run("acme", () -> service.recover(bad.id()));
                }
                return false;
            });
            await().atMost(Duration.ofSeconds(15)).until(() -> tasks.findTask(id).orElseThrow().status().name().equals("DONE"));

            assertThat(summaries).hasSize(2);
            assertThat(summaries.get(0)).contains("DONE", "ERROR", "失败原因", "还能补派");
            assertThat(summaries.get(1)).contains("第 2 轮", "3 个子任务");
            assertThat(service.lastAnswer(id)).contains("补派补上");
            assertThat(service.subtaskRoom(id)).isEqualTo(8); // the replacement didn't use up the limit
        } finally {
            loop.interrupt();
        }
    }

    @Test
    void aFollowUpStartsFromWhatTheTaskBeforeCameToAndTasksGatherUnderTags() {
        InMemoryTaskStore tasks = new InMemoryTaskStore();
        List<String> prompts = Collections.synchronizedList(new ArrayList<>());
        AgentRunner runner = new AgentRunner() {
            @Override public AgentType type() { return AgentType.CLAUDE; }
            @Override public void run(AgentRunRequest req, AgentEventSink sink, Cancellation c) {
                prompts.add(req.prompt());
                reply(req, sink, prompts.size() == 1 ? "第一轮结论：市场规模 42 亿" : "第二轮结论");
            }
        };
        TaskService service = service(runner, tasks);
        service.setLinks(new InMemoryLinks());
        service.setTagStore(new InMemoryTags());

        String first = service.create(brief("市场规模调研")).id();
        awaitStatus(tasks, first, "DONE");
        CreateTaskRequest next = new CreateTaskRequest("接着查增速", "在上次基础上查增速", null, null, null, null, null, null,
                "general", null, first);
        assertThatThrownBy(() -> service.create(next, "someone-else")).isInstanceOf(TaskNotFoundException.class);
        String second = service.create(next).id();
        awaitStatus(tasks, second, "DONE");

        assertThat(prompts.get(1)).contains("前情", "第一轮结论：市场规模 42 亿", tasks.findTask(first).orElseThrow().workspaceDir(),
                "在上次基础上查增速");
        assertThat(service.relations(first, "tester").followUps()).extracting(TaskDto::id).containsExactly(second);
        assertThat(service.relations(second, "tester").continuesFrom().id()).isEqualTo(first);

        assertThat(service.setTags(first, "tester", List.of(" 竞品 ", "竞品", "#定价", "")).tags()).containsExactly("竞品", "定价");
        service.setTags(second, "tester", List.of("竞品"));
        assertThat(service.page("tester", null, "定价", null, null, 1, 20).items()).extracting(TaskDto::id).containsExactly(first);
        assertThat(service.facets("tester").tags()).extracting(f -> f.key() + "×" + f.count()).containsExactly("竞品×2", "定价×1");
    }

    @Test
    void projectTasksCarryTheProjectContextAndListItsReposFirst() {
        List<String> prompts = Collections.synchronizedList(new ArrayList<>());
        AgentRunner runner = new AgentRunner() {
            @Override public AgentType type() { return AgentType.CLAUDE; }
            @Override public void run(AgentRunRequest req, AgentEventSink sink, Cancellation c) {
                prompts.add(req.prompt() + "\n@@\n" + req.systemPrompt());
                sink.emit(new AgentEvent(req.sessionId(), null, 0, AgentEventType.RESULT, "交付完成。", Instant.now()));
            }
        };
        InMemoryTaskStore tasks = new InMemoryTaskStore();
        TaskService service = service(runner, tasks, 1); // one pool session: the second task reuses it
        com.superagent.core.project.ProjectAccess projects = org.mockito.Mockito.mock(com.superagent.core.project.ProjectAccess.class);
        org.mockito.Mockito.when(projects.context(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any()))
                .thenAnswer(i -> tasks.findTask(i.getArgument(1)).filter(t -> t.title().equals("项目里的活")).isPresent() ? Optional.of("## 项目共同上下文（项目「看板」）\n约定：金额两位小数")
                        : Optional.empty());
        org.mockito.Mockito.when(projects.reposOfAgent("a1")).thenReturn(List.of(new com.superagent.core.project.ProjectRepo(
                "r1", "p1", "api", "/code/api", "main", "pr", "后端服务", 0, Instant.now(), Instant.now())));
        service.setProjects(projects);

        String first = service.create(new CreateTaskRequest("项目里的活", "项目里的活：做完并验证。", null, "my-repo", "main", null, null, null, "general")).id();
        await().atMost(Duration.ofSeconds(5)).until(() -> tasks.findTask(first).map(t -> t.status().name()).orElse("").equals("DONE"));
        String second = service.create(new CreateTaskRequest("项目外的活", "项目外的活：做完并验证。", null, "my-repo", "main", null, null, null, "general")).id();
        await().atMost(Duration.ofSeconds(5)).until(() -> tasks.findTask(second).map(t -> t.status().name()).orElse("").equals("DONE"));

        assertThat(prompts.stream().filter(p -> p.contains("项目里的活"))).isNotEmpty().allMatch(p -> p.contains("金额两位小数"));
        assertThat(prompts.stream().filter(p -> p.contains("项目外的活"))).isNotEmpty().noneMatch(p -> p.contains("项目共同上下文"));
        assertThat(TaskService.withToolRules("做事", true)).contains("【交付规则】", "【沉淀规则】", "【省调用规则】", "memory_write");
        assertThat(TaskService.withToolRules("做事", false)).isEqualTo("做事");

    }

    @Test
    void projectColleaguesCarryATaskOnButOnlyItsCreatorOrTheProjectOwnerStopsIt() {
        InMemoryTaskStore tasks = new InMemoryTaskStore();
        TaskService service = service(new FakeRunner(() -> "done."), tasks);
        var projects = org.mockito.Mockito.mock(com.superagent.core.project.ProjectAccess.class);
        org.mockito.Mockito.when(projects.projectOfTask(org.mockito.ArgumentMatchers.anyString())).thenReturn(Optional.of("p1"));
        org.mockito.Mockito.when(projects.member("p1", "bob")).thenReturn(true);
        org.mockito.Mockito.when(projects.member("p1", "carol")).thenReturn(true);
        org.mockito.Mockito.when(projects.owns("p1", "carol")).thenReturn(true);
        // Stubbed once: re-stubbing while a resumed task's thread calls the mock isn't safe.
        var archived = new java.util.concurrent.atomic.AtomicBoolean();
        org.mockito.Mockito.when(projects.projectArchived("p1")).thenAnswer(i -> archived.get());
        for (String member : List.of("bob", "carol")) {
            org.mockito.Mockito.when(projects.visibleThroughProject(org.mockito.ArgumentMatchers.any(),
                    org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.eq(member))).thenReturn(true);
        }
        service.setProjects(projects);
        Instant now = Instant.now();
        java.util.function.BiConsumer<String, com.superagent.core.task.TaskStatus> save = (id, status) -> tasks.save(new Task(id,
                "alice's", "brief", com.superagent.core.task.TaskSource.TASK_FORM, null, null, null, status, 50,
                BigDecimal.ZERO, "m", AgentType.CLAUDE, null, "alice", null, now, now, now, null));
        save.accept("t-asks", com.superagent.core.task.TaskStatus.NEEDS_CONFIRMATION);
        save.accept("t-stopped", com.superagent.core.task.TaskStatus.STOPPED);

        assertThatThrownBy(() -> service.stop("t-asks", "bob")).isInstanceOf(TaskForbiddenException.class);
        assertThatThrownBy(() -> service.delete("t-asks", "bob")).isInstanceOf(TaskForbiddenException.class);
        assertThatThrownBy(() -> service.resume("t-stopped", "dave")).isInstanceOf(TaskNotFoundException.class);
        service.resume("t-stopped", "bob"); // a member carries it on, as alice's task
        assertThat(tasks.findTask("t-stopped").orElseThrow().createdBy()).isEqualTo("alice");
        service.stop("t-asks", "carol");
        assertThat(tasks.findTask("t-asks").orElseThrow().status()).isEqualTo(com.superagent.core.task.TaskStatus.STOPPED);

        archived.set(true);
        save.accept("t-old", com.superagent.core.task.TaskStatus.STOPPED);
        assertThatThrownBy(() -> service.resume("t-old", "bob")).isInstanceOf(TaskForbiddenException.class);
    }

    @Test
    void workListLeavesOutAutomationTasks() {
        InMemoryTaskStore tasks = new InMemoryTaskStore();
        TaskService service = service(new FakeRunner(() -> "done."), tasks);
        Instant now = Instant.now();
        tasks.save(new Task("t-mine", "mine", "brief", com.superagent.core.task.TaskSource.TASK_FORM,
                null, null, null, com.superagent.core.task.TaskStatus.DONE, 100, BigDecimal.ZERO,
                "m", AgentType.CLAUDE, "/ws", "alice", null, now, now, now, now));
        tasks.save(new Task("t-auto", "nightly", "brief", com.superagent.core.task.TaskSource.AUTOMATION,
                null, null, null, com.superagent.core.task.TaskStatus.DONE, 100, BigDecimal.ZERO,
                "m", AgentType.CLAUDE, "/ws", "alice", null, now, now, now, now));

        assertThat(service.page("alice", null, null, null, TaskService.NOT_AUTOMATION, 1, 20).items())
                .extracting(TaskDto::id).containsExactly("t-mine");
        assertThat(service.page("alice", null, null, null, "automation", 1, 20).items())
                .extracting(TaskDto::id).containsExactly("t-auto");
        assertThat(service.facets("alice").sources()).extracting(f -> f.key() + "×" + f.count()).containsExactly("task_form×1");
    }

    @Test
    void independentCheckTurnsLeaveOutTheDoerButKeepTheProject() {
        List<String> systemPrompts = Collections.synchronizedList(new ArrayList<>());
        List<Integer> thinking = Collections.synchronizedList(new ArrayList<>());
        AgentRunner runner = new AgentRunner() {
            @Override public AgentType type() { return AgentType.CLAUDE; }
            @Override public void run(AgentRunRequest req, AgentEventSink sink, Cancellation c) {
                systemPrompts.add(req.systemPrompt());
                thinking.add(req.thinkingTokens());
                sink.emit(new AgentEvent(req.sessionId(), null, 0, AgentEventType.RESULT, "好了。", Instant.now()));
            }
        };
        InMemoryTaskStore tasks = new InMemoryTaskStore();
        com.superagent.core.task.TaskAgentStore taskAgents = org.mockito.Mockito.mock(com.superagent.core.task.TaskAgentStore.class);
        org.mockito.Mockito.when(taskAgents.agentOf(org.mockito.ArgumentMatchers.any())).thenReturn(Optional.of("a1"));
        TaskService service = new TaskService(tasks, new InMemoryTaskPhaseStore(), new InMemoryTaskRunStateStore(),
                new InMemoryRunStore(), List.of(runner), IMAGES,
                System.getProperty("java.io.tmpdir") + "/sa-test-" + UUID.randomUUID(), "", "", false, 5, "tester",
                null, null, taskAgents, null, null);
        service.setDoers(new com.superagent.core.task.TaskDoers() {
            @Override public Optional<Doer> doer(String agentId) {
                return Optional.of(new Doer("小审", "人设：严谨的工程师", "记忆：用户偏好中文"));
            }
            @Override public Optional<String> name(String agentId) { return Optional.of("小审"); }
        });
        com.superagent.core.project.ProjectAccess projects = org.mockito.Mockito.mock(com.superagent.core.project.ProjectAccess.class);
        org.mockito.Mockito.when(projects.context(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any()))
                .thenReturn(Optional.of("## 项目共同上下文（项目「看板」）\n约定：金额两位小数"));
        service.setProjects(projects);
        String id = service.create(brief("检查轮")).id();
        awaitStatus(tasks, id, "DONE");
        Task task = tasks.findTask(id).orElseThrow();

        systemPrompts.clear();
        thinking.clear();
        service.harnessHost.turn(task, "开发", "s-dev", true, "dev", new Cancellation());
        service.harnessHost.reviewTurn(task, null, "审查", "s-review", "review", new Cancellation());
        service.harnessHost.turnOn(task, null, "检查", "s-check", "check", new Cancellation());

        assertThat(systemPrompts).hasSize(3);
        assertThat(systemPrompts.get(0)).contains("## 你是谁\n你是「小审」，这个任务由你自己执行。", "人设：严谨的工程师",
                "## 你的记忆（之前和用户共事时记下的）\n记忆：用户偏好中文", "金额两位小数");
        assertThat(systemPrompts.get(0).indexOf("你是谁")).isLessThan(systemPrompts.get(0).indexOf("项目共同上下文"));
        assertThat(systemPrompts.subList(1, 3)).allSatisfy(p -> assertThat(p)
                .contains("## 项目共同上下文（项目「看板」）", "金额两位小数")
                .doesNotContain("你是「", "这个任务由你自己执行", "人设：严谨的工程师", "你的记忆", "记忆：用户偏好中文"));
        // A judging turn (review, check) thinks at most this much; the turn that does the work has no cap.
        assertThat(thinking).containsExactly(null, TaskService.REVIEW_THINKING_TOKENS, TaskService.REVIEW_THINKING_TOKENS);
    }

    @Test
    void handoverKeepsPendingAndWaitingTasksRunningOnlyStopsActiveOnes() {
        InMemoryTaskStore tasks = new InMemoryTaskStore();
        TaskService service = service(new FakeRunner(() -> "done."), tasks);
        Instant now = Instant.now();
        tasks.save(new Task("t-wait", "waiting parent", "brief", com.superagent.core.task.TaskSource.TASK_FORM,
                "repo", "main", null, com.superagent.core.task.TaskStatus.WAITING, 40, BigDecimal.ZERO,
                "m", AgentType.CLAUDE, "/ws", "alice", null, now, now, null, now));
        tasks.save(new Task("t-pend", "queued", "brief", com.superagent.core.task.TaskSource.TASK_FORM,
                "repo", "main", null, com.superagent.core.task.TaskStatus.PENDING, 0, BigDecimal.ZERO,
                "m", AgentType.CLAUDE, null, "alice", null, now, null, null, now));
        tasks.save(new Task("t-run", "active", "brief", com.superagent.core.task.TaskSource.TASK_FORM,
                "repo", "main", null, com.superagent.core.task.TaskStatus.RUNNING, 20, BigDecimal.ZERO,
                "m", AgentType.CLAUDE, "/ws", "alice", null, now, now, null, now));
        tasks.save(new Task("t-confirm", "confirm", "brief", com.superagent.core.task.TaskSource.TASK_FORM,
                "repo", "main", null, com.superagent.core.task.TaskStatus.NEEDS_CONFIRMATION, 60, BigDecimal.ZERO,
                "m", AgentType.CLAUDE, "/ws", "alice", null, now, now, null, now));

        TaskService.TaskHandoverResult result = service.transferOwnership("alice", "bob");

        assertThat(result.stopped()).isEqualTo(2);
        assertThat(result.reassigned()).isEqualTo(4);
        assertThat(tasks.findTask("t-wait").orElseThrow().status()).isEqualTo(com.superagent.core.task.TaskStatus.WAITING);
        assertThat(tasks.findTask("t-wait").orElseThrow().createdBy()).isEqualTo("bob");
        assertThat(tasks.findTask("t-pend").orElseThrow().status()).isEqualTo(com.superagent.core.task.TaskStatus.PENDING);
        assertThat(tasks.findTask("t-pend").orElseThrow().createdBy()).isEqualTo("bob");
        assertThat(tasks.findTask("t-run").orElseThrow().status()).isEqualTo(com.superagent.core.task.TaskStatus.STOPPED);
        assertThat(tasks.findTask("t-run").orElseThrow().createdBy()).isEqualTo("bob");
        assertThat(tasks.findTask("t-confirm").orElseThrow().status()).isEqualTo(com.superagent.core.task.TaskStatus.STOPPED);
        assertThat(tasks.findTask("t-confirm").orElseThrow().createdBy()).isEqualTo("bob");
    }

    @Test
    void handoverRequeuesPendingWorkSoSuccessorCanStartIt() throws Exception {
        InMemoryTaskStore tasks = new InMemoryTaskStore();
        CountDownLatch hold = new CountDownLatch(1);
        AgentRunner slow = new AgentRunner() {
            @Override public AgentType type() { return AgentType.CLAUDE; }
            @Override public void run(AgentRunRequest req, AgentEventSink sink, Cancellation c) {
                try {
                    // First turn holds the owner's only slot; later turns (successor) finish.
                    if (!hold.await(5, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("handover test latch timed out");
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                if (c.isCancelled()) {
                    return;
                }
                sink.emit(new AgentEvent(req.sessionId(), null, 0, AgentEventType.RESULT, "done", Instant.now()));
            }
        };
        TaskService service = service(slow, tasks, 1); // alice at parallel cap after the first starts
        String running = service.create(brief("holds slot"), "alice").id();
        await().atMost(Duration.ofSeconds(3)).until(() ->
                tasks.findTask(running).map(t -> t.status().name()).orElse("").equals("RUNNING"));
        String queued = service.create(brief("waiting in queue"), "alice").id();
        await().atMost(Duration.ofSeconds(2)).until(() ->
                tasks.findTask(queued).map(t -> t.status() == com.superagent.core.task.TaskStatus.PENDING
                        && t.workspaceDir() == null).orElse(false));

        service.transferOwnership("alice", "bob");
        hold.countDown(); // release the cancelled first turn

        await().atMost(Duration.ofSeconds(5)).until(() ->
                tasks.findTask(queued).map(t -> t.status().name()).orElse("").equals("DONE"));
        assertThat(tasks.findTask(queued).orElseThrow().createdBy()).isEqualTo("bob");
        assertThat(tasks.findTask(running).orElseThrow().status())
                .isIn(com.superagent.core.task.TaskStatus.STOPPED, com.superagent.core.task.TaskStatus.DONE);
        assertThat(tasks.findTask(running).orElseThrow().createdBy()).isEqualTo("bob");
    }
    @Test
    void ownComputerTasksUseOnlyEnabledTaskModels() {
        InMemoryTaskStore tasks = new InMemoryTaskStore();
        AgentRunner runner = new AgentRunner() {
            @Override public AgentType type() { return AgentType.CLAUDE; }
            @Override public void run(AgentRunRequest req, AgentEventSink sink, Cancellation c) { }
        };
        TaskService service = service(runner, tasks);
        service.setModelSelection(new com.superagent.core.task.TaskModelSelector() {
            @Override public boolean enabled() { return true; }
            @Override public List<ModelOption> taskModels() { return List.of(new ModelOption("approved", "claude")); }
            @Override public Optional<com.superagent.core.task.TaskModelChoice> choose(Task t) { return Optional.empty(); }
            @Override public Optional<com.superagent.core.task.TaskModelChoice> escalate(Task t, String failure) { return Optional.empty(); }
        }, null);
        var places = org.mockito.Mockito.mock(com.superagent.worker.hub.RunLocations.class);
        org.mockito.Mockito.when(places.decideForTask(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any()))
                .thenReturn(com.superagent.worker.hub.RunLocations.MY_COMPUTER);
        service.setRunLocations(places);
        service.useScheduler(() -> { });
        String id = service.create(briefFor("create", "claude", null)).id();
        assertThat(tasks.findTask(id).orElseThrow().model()).isEqualTo("approved");
        assertThatThrownBy(() -> service.create(briefFor("blocked", "claude", "unlisted")))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("未允许用于任务");
    }

    /**
     * A company with no task model for the CLI (none of its own: its work runs on its employees' computers) still makes
     * the task: on their own sign-in it runs the CLI's own default. Named no CLI, it gets one that's on their computer.
     */
    @Test
    void ownComputerTasksWithNoTaskModelRunTheCliThereOnItsDefault() {
        InMemoryTaskStore tasks = new InMemoryTaskStore();
        AgentRunner claude = new AgentRunner() {
            @Override public AgentType type() { return AgentType.CLAUDE; }
            @Override public boolean runsOnOwnSignIn() { return true; }
            @Override public void run(AgentRunRequest req, AgentEventSink sink, Cancellation c) { }
        };
        AgentRunner qoder = new AgentRunner() {
            @Override public AgentType type() { return AgentType.QODER; }
            @Override public boolean runsOnOwnSignIn() { return true; }
            @Override public void run(AgentRunRequest req, AgentEventSink sink, Cancellation c) { }
        };
        TaskService service = new TaskService(tasks, new InMemoryTaskPhaseStore(), new InMemoryTaskRunStateStore(),
                new InMemoryRunStore(), List.of(claude, qoder), IMAGES,
                System.getProperty("java.io.tmpdir") + "/sa-test-" + UUID.randomUUID(), "", "", false, 50, "tester",
                null, null, null, null, null);
        service.setModelSelection(new com.superagent.core.task.TaskModelSelector() {
            @Override public boolean enabled() { return true; }
            @Override public List<ModelOption> taskModels() { return List.of(); }
            @Override public Optional<com.superagent.core.task.TaskModelChoice> choose(Task t) { return Optional.empty(); }
            @Override public Optional<com.superagent.core.task.TaskModelChoice> escalate(Task t, String failure) { return Optional.empty(); }
        }, null);
        var places = org.mockito.Mockito.mock(com.superagent.worker.hub.RunLocations.class);
        org.mockito.Mockito.when(places.decideForTask(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any()))
                .thenReturn(com.superagent.worker.hub.RunLocations.MY_COMPUTER);
        service.setRunLocations(places);
        var placement = org.mockito.Mockito.mock(com.superagent.worker.hub.WorkspacePlacement.class);
        org.mockito.Mockito.when(placement.runnersOnTheirComputer(org.mockito.ArgumentMatchers.any())).thenReturn(List.of("qoder"));
        service.setPlacement(placement);
        service.useScheduler(() -> { });

        Task named = tasks.findTask(service.create(briefFor("named", "claude", null)).id()).orElseThrow();
        assertThat(named.model()).as("its own default there").isNull();
        assertThat(named.agentType()).as("the CLI asked for stays").isEqualTo(AgentType.CLAUDE);
        Task unnamed = tasks.findTask(service.create(briefFor("unnamed", null, null)).id()).orElseThrow();
        assertThat(unnamed.agentType()).as("the one on their computer").isEqualTo(AgentType.QODER);
        assertThat(unnamed.model()).isNull();
    }

    /**
     * Every turn checks its model against the company's task models. On an employee's computer a task with no model
     * (an empty one included) runs the CLI's default there, though the company lists none; elsewhere it still may not.
     */
    @Test
    void aTurnOnTheirComputerWithNoModelRunsTheCliDefaultThoughTheCompanyListsNone() {
        assertThat(new Task("t", "t", "b", TaskSource.TASK_FORM, null, null, null, TaskStatus.PENDING, 0, null, " ",
                AgentType.QODER, null, "tester", null, Instant.now(), null, null, Instant.now()).model()).as("blank is no model").isNull();
        for (boolean theirs : new boolean[] {true, false}) {
            InMemoryTaskStore tasks = new InMemoryTaskStore();
            List<String> models = Collections.synchronizedList(new ArrayList<>());
            AgentRunner qoder = new AgentRunner() {
                @Override public AgentType type() { return AgentType.QODER; }
                @Override public boolean runsOnOwnSignIn() { return true; }
                @Override public void run(AgentRunRequest req, AgentEventSink sink, Cancellation c) {
                    models.add(String.valueOf(req.model()));
                    sink.emit(new AgentEvent(req.sessionId(), null, 0, AgentEventType.RESULT, "done", Instant.now()));
                }
            };
            TaskService service = new TaskService(tasks, new InMemoryTaskPhaseStore(), new InMemoryTaskRunStateStore(),
                    new InMemoryRunStore(), List.of(qoder), IMAGES,
                    System.getProperty("java.io.tmpdir") + "/sa-test-" + UUID.randomUUID(), "", "", false, 50, "tester",
                    null, null, null, null, null);
            service.setModelSelection(new com.superagent.core.task.TaskModelSelector() {
                @Override public boolean enabled() { return true; }
                @Override public List<ModelOption> taskModels() { return List.of(); }
                @Override public Optional<com.superagent.core.task.TaskModelChoice> choose(Task t) { return Optional.empty(); }
                @Override public Optional<com.superagent.core.task.TaskModelChoice> escalate(Task t, String failure) { return Optional.empty(); }
            }, null);
            com.superagent.worker.hub.PersonalRuns own = org.mockito.Mockito.mock(com.superagent.worker.hub.PersonalRuns.class);
            org.mockito.Mockito.when(own.ownerOf(org.mockito.ArgumentMatchers.any()))
                    .thenReturn(theirs ? Optional.of("tester") : Optional.empty());
            org.mockito.Mockito.when(own.onTheirAccount(org.mockito.ArgumentMatchers.any())).thenAnswer(i -> i.getArgument(0));
            service.setPersonalRuns(own);
            service.useScheduler(() -> { });

            String id = service.create(briefFor("修个 bug", "qoder", null)).id();
            service.awaitingAdmission().forEach(service::admit);
            if (theirs) {
                awaitStatus(tasks, id, "DONE");
                assertThat(models).as("the CLI's own default there").containsExactly("null");
            } else {
                org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(10)).until(() ->
                        tasks.findTask(id).map(t -> t.status() != TaskStatus.PENDING && t.status() != TaskStatus.RUNNING).orElse(false));
                assertThat(models).as("the cloud still needs a task model").isEmpty();
            }
        }
    }

}
