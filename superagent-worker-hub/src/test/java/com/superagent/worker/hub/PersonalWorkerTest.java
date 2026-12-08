package com.superagent.worker.hub;

import com.superagent.core.error.BusyException;
import com.superagent.core.error.ForbiddenException;
import com.superagent.core.error.NotFoundException;
import com.superagent.core.settings.SystemSettingStore;
import com.superagent.core.tenant.TenantContext;
import com.superagent.core.worker.Worker;
import com.superagent.core.worker.WorkerBindingStore;
import com.superagent.runtime.process.LocalProcessLauncher;
import com.superagent.runtime.workspace.LocalWorkspaceFiles;
import com.superagent.worker.WorkerSession;
import com.superagent.worker.protocol.Loopback;
import com.superagent.worker.protocol.Message;
import com.superagent.worker.protocol.Wire;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

/**
 * v0.4 §4, §7: an employee binds their own computer with a one-time code their company allows; it becomes their
 * personal Worker, takes nothing from the platform's pool, and stops when they remove it or leave.
 */
class PersonalWorkerTest {

    private final InMemoryWorkerStore store = new InMemoryWorkerStore();
    private final String company = "c-" + java.util.UUID.randomUUID();

    /** Settings per company, in memory. */
    private final Map<String, Map<String, String>> settingRows = new ConcurrentHashMap<>();
    private final SystemSettingStore settings = new SystemSettingStore() {
        @Override public Map<String, String> all() { return Map.copyOf(settingRows.getOrDefault(TenantContext.require(), Map.of())); }
        @Override public void put(String key, String value) {
            settingRows.computeIfAbsent(TenantContext.require(), k -> new ConcurrentHashMap<>()).put(key, value);
        }
    };
    private final WorkerBindingStore bindings = new WorkerBindingStore() {
        private final Map<String, Binding> rows = new ConcurrentHashMap<>();
        @Override public void add(String h, String user, Instant until) { rows.put(h, new Binding(TenantContext.require(), user, until)); }
        @Override public Optional<Binding> find(String h, Instant now) {
            return Optional.ofNullable(rows.get(h)).filter(b -> !b.expiresAt().isBefore(now));
        }
        @Override public boolean take(String h) { return rows.remove(h) != null; }
    };

    /** A computer connects with {@code secret} and registers; its id once registered. */
    private String connect(WorkerRegistry registry, WorkerService service, String secret, Path base) {
        java.util.Set<String> before = java.util.Set.copyOf(registry.online());
        connectOnly(registry, service, secret, base);
        await().atMost(Duration.ofSeconds(5)).until(() -> registry.online().stream().anyMatch(id -> !before.contains(id)));
        String id = registry.online().stream().filter(x -> !before.contains(x)).findFirst().orElseThrow();
        machines.put(id, lastPair);
        return id;
    }

    /** The computer's side of each connection, by its Worker id once registered: what it sends goes to the control plane. */
    private final Map<String, Loopback.Pair> machines = new ConcurrentHashMap<>();
    private volatile Loopback.Pair lastPair;

    private void connectOnly(WorkerRegistry registry, WorkerService service, String secret, Path base) {
        WorkerConnection conn = new WorkerConnection(service.authenticate(secret).orElseThrow(), service, registry);
        WorkerSession machine = new WorkerSession(new LocalProcessLauncher(null), new LocalWorkspaceFiles());
        Loopback.Pair pair = Loopback.join(conn, machine);
        lastPair = pair;
        conn.attach(pair.a());
        machine.attach(pair.b());
        pair.b().send(new Message.Register("ada-mac", Wire.MAJOR, Wire.MINOR, List.of(),
                Map.of("workspaces", base.toString(), "clis", List.of("claude", "git"), "capacity", 4,
                        "allowedDirs", List.of(base.resolve("code").toString()),
                        "models", Map.of("qoderclicn", List.of("GLM-5.4", "Qwen4-Max")))));
    }

    @Test
    void anEmployeesOwnComputerIsTheirsAloneAndStopsWhenTheyLeave(@TempDir Path base) {
        try (WorkerRegistry registry = new WorkerRegistry()) {
            WorkerService service = new WorkerService(store, registry);
            PersonalWorkerSettings personal = new PersonalWorkerSettings(settings);
            service.setPersonal(bindings, personal);
            WorkspacePlacement placement = new WorkspacePlacement(store, registry);

            TenantContext.run(company, () -> assertThatThrownBy(() -> service.newBindingCode("ada"))
                    .as("off by default").isInstanceOf(ForbiddenException.class));
            WorkerService.BindingCode code = TenantContext.call(company, () -> {
                personal.setAllowed(true);
                return service.newBindingCode("ada");
            });
            assertThat(code.code()).startsWith(WorkerService.BINDING);
            assertThat(code.expiresAt()).isAfter(Instant.now().plus(Duration.ofMinutes(14)));

            String id = connect(registry, service, code.code(), base);
            Worker mine = store.find(id).orElseThrow();
            assertThat(mine.kind()).isEqualTo(Worker.Kind.PERSONAL);
            assertThat(mine.companyId()).isEqualTo(company);
            assertThat(mine.ownerId()).isEqualTo("ada");
            assertThat(service.authenticate(code.code())).as("a code binds one computer").isEmpty();

            TenantContext.run(company, () -> {
                assertThat(service.mine("ada")).extracting(Worker::id).containsExactly(id);
                assertThat(service.mine("bob")).isEmpty();
                assertThatThrownBy(() -> placement.place("chats", "s1", "claude", "bob"))
                        .as("not in the platform's pool").isInstanceOf(BusyException.class);
                assertThatThrownBy(() -> service.removeMine("bob", id)).isInstanceOf(NotFoundException.class);
            });

            service.revokeOwnedBy(company, "ada");
            assertThat(store.find(id).orElseThrow().state()).isEqualTo(Worker.State.REVOKED);
            assertThat(registry.online()).doesNotContain(id);

            // Turned off: a code made before no longer binds.
            WorkerService.BindingCode late = TenantContext.call(company, () -> service.newBindingCode("ada"));
            TenantContext.run(company, () -> personal.setAllowed(false));
            assertThat(service.authenticate(late.code())).isEmpty();
        }
    }

    /**
     * v0.4 §5: "on my computer" goes to that employee's own computer only, never another's nor the platform's; their
     * preferred one is kept per place; once the company turns them off nothing more goes there; and a computer works
     * for its own company alone.
     */
    @Test
    void myComputerMeansMineOnlyAndOnlyWhileTheCompanyAllowsIt(@TempDir Path base) throws Exception {
        try (WorkerRegistry registry = new WorkerRegistry()) {
            WorkerService service = new WorkerService(store, registry);
            PersonalWorkerSettings personal = new PersonalWorkerSettings(settings);
            service.setPersonal(bindings, personal);
            WorkspacePlacement placement = new WorkspacePlacement(store, registry);
            placement.setPersonal(personal);
            Map<String, String> preferred = new ConcurrentHashMap<>();
            placement.setPreferences(new com.superagent.core.worker.WorkerPreferenceStore() {
                @Override public Optional<String> find(String user, String runOn) { return Optional.ofNullable(preferred.get(user + "/" + runOn)); }
                @Override public void save(String user, String runOn, String worker, Instant at) { preferred.put(user + "/" + runOn, worker); }
            });
            String adaCode = TenantContext.call(company, () -> {
                personal.setAllowed(true);
                return service.newBindingCode("ada").code();
            });
            String ada = connect(registry, service, adaCode, base.resolve("ada"));
            String bob = connect(registry, service, TenantContext.call(company, () -> service.newBindingCode("bob").code()), base.resolve("bob"));
            String mine = com.superagent.core.worker.WorkerPreferenceStore.MY_COMPUTER;

            TenantContext.run(company, () -> {
                String ws = placement.place("chats", "s1", "claude", "ada", mine);
                assertThat(com.superagent.core.workspace.WorkspaceRef.of(ws).worker()).isEqualTo(ada);
                assertThat(ws).contains("/" + company + "/ada/chats/s1");
                assertThat(preferred).containsEntry("ada/" + mine, ada).doesNotContainKey("ada/cloud");
                assertThat(com.superagent.core.workspace.WorkspaceRef.of(placement.place("tasks", "t1", "claude", "bob", mine)).worker())
                        .isEqualTo(bob);
                assertThatThrownBy(() -> placement.place("chats", "s2", "claude", "carl", mine))
                        .as("no computer of theirs").isInstanceOf(BusyException.class).hasMessageContaining("你的电脑不在线");
                assertThatThrownBy(() -> placement.place("chats", "s3", "codex", "ada", mine))
                        .as("not a CLI it has").isInstanceOf(BusyException.class);
                assertThat(placement.usable(ws)).isTrue();
                assertThat(placement.fits(ws, mine, "ada")).isTrue();
                assertThat(placement.fits(ws, mine, "bob")).as("someone else's computer").isFalse();
                assertThat(placement.fits(ws, "cloud", "ada")).as("not the cloud").isFalse();

                // A coding task's code (v0.4 §8): on their computer, their own repository only where they let agents in.
                WorkspacePlacement.CodeMachine clone = placement.forCode(null, "claude", "ada", mine);
                assertThat(clone.worker()).isEqualTo(ada);
                assertThat(clone.workRoot()).endsWith("/" + company + "/ada");
                String app = base.resolve("ada/code/app").toString();
                assertThat(placement.forCode(app, "claude", "ada", mine).codeRoots())
                        .containsExactly(base.resolve("ada/code").toString());
                assertThatThrownBy(() -> placement.forCode("/etc/app", "claude", "ada", mine))
                        .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("不在你电脑上允许 Agent 使用的目录里");
                assertThatThrownBy(() -> placement.forCode(app, "claude", "ada", "cloud"))
                        .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("只能在「我的电脑」上做");
                assertThatThrownBy(() -> placement.forCode(null, "claude", "carl", mine))
                        .isInstanceOf(MyComputerOfflineException.class);

                // What a chat on their computer can run on their own sign-in: the runners its programs serve.
                assertThat(placement.runnersOnTheirComputer("ada")).containsExactly("claude", "glm");
                assertThat(placement.runnersOnTheirComputer("carl")).isEmpty();
                // The models her accounts there may use, for a CLI that lists them (by runner or program name).
                assertThat(placement.modelsOnTheirComputer("ada", "qoder")).containsExactly("GLM-5.4", "Qwen4-Max");
                assertThat(placement.modelsOnTheirComputer("ada", "claude")).isEmpty();

                // Background work done for her (memory, file tags) with no cloud Worker online: on her own computer.
                assertThat(placement.scratchFor("ada", null, "claude")).hasValueSatisfying(at -> {
                    assertThat(at.ownComputerOf()).isEqualTo("ada");
                    assertThat(com.superagent.core.workspace.WorkspaceRef.of(at.root()).worker()).isEqualTo(ada);
                    assertThat(at.root()).endsWith("/" + company + "/ada/scratch");
                    assertThat(at.clis()).containsExactly("claude", "glm");
                });
                assertThat(placement.scratchFor("carl", null, "claude")).as("no computer of his, no cloud").isEmpty();
                assertThat(placement.scratchFor(null, null, "claude")).as("the platform's own work: never anyone's").isEmpty();

                personal.setAllowed(false);
                assertThatThrownBy(() -> placement.place("chats", "s4", "claude", "ada", mine)).isInstanceOf(BusyException.class);
                assertThat(placement.usable(ws)).as("turned off: nothing more goes there").isFalse();
            });

            Routing routing = new Routing(registry);
            routing.setWorkers(store);
            TenantContext.run("other-company", () -> assertThatThrownBy(() -> routing.link(ada))
                    .isInstanceOf(java.io.IOException.class).hasMessageContaining("another company"));
            TenantContext.callChecked(company, () -> routing.link(ada)); // its own: fine
            // Whatever path built it, a run carrying a company model credential never leaves for an employee's computer.
            com.superagent.core.process.LaunchSpec keyed = com.superagent.core.process.LaunchSpec.of(java.util.List.of("true"),
                    base).on(ada).companyKey(true);
            TenantContext.run(company, () -> assertThatThrownBy(() -> routing.launcher().launch(keyed))
                    .isInstanceOf(java.io.IOException.class).hasMessageContaining("公司的模型凭证"));
        }
    }

    /**
     * v0.4 §7: a task runs as asked, else where its parent does, else where its owner runs that agent; their own
     * computer only while the company allows it.
     */
    @Test
    void whereATaskRunsIsDecidedOnceWhenItIsMade() {
        Map<String, String> rows = new ConcurrentHashMap<>();
        com.superagent.core.worker.RunLocationStore store = new com.superagent.core.worker.RunLocationStore() {
            @Override public Optional<String> ofAgent(String u, String a) { return Optional.ofNullable(rows.get("a/" + u + "/" + a)); }
            @Override public void setForAgent(String u, String a, String r) { put("a/" + u + "/" + a, r); }
            @Override public Optional<String> ofTask(String t) { return Optional.ofNullable(rows.get("t/" + t)); }
            @Override public void setForTask(String t, String r) { put("t/" + t, r); }
            private void put(String k, String r) { if (r == null) rows.remove(k); else rows.put(k, r); }
        };
        PersonalWorkerSettings personal = new PersonalWorkerSettings(settings);
        RunLocations locations = new RunLocations(store, personal);
        TenantContext.run(company, () -> {
            assertThatThrownBy(() -> locations.setForAgent("ada", "a1", "my_computer")).as("not allowed yet")
                    .isInstanceOf(com.superagent.core.error.ForbiddenException.class);
            personal.setAllowed(true);
            assertThat(locations.setForAgent("ada", "a1", "my_computer")).isEqualTo("my_computer");
            assertThatThrownBy(() -> locations.setForAgent("ada", "a1", "moon")).isInstanceOf(IllegalArgumentException.class);

            assertThat(locations.decideForTask("t1", null, "ada", "a1", null)).as("her choice for the agent").isEqualTo("my_computer");
            assertThat(locations.decideForTask("t2", null, "bob", "a1", null)).as("bob's own: none").isEqualTo("cloud");
            assertThat(locations.decideForTask("t3", "cloud", "ada", "a1", null)).as("asked for").isEqualTo("cloud");
            assertThat(locations.decideForTask("t4", null, "ada", null, "t1")).as("a subtask or follow-on: its origin's").isEqualTo("my_computer");
            assertThat(locations.decideForTask("t6", null, "ada", "a1", "t3")).as("its origin's, over the agent's").isEqualTo("cloud");
            assertThat(locations.decideForTask("t5", null, "ada", null, null)).as("no agent: the cloud").isEqualTo("cloud");

            // A company whose people work on their own computers: theirs by default, until they choose for an agent.
            personal.setDefaultRunOn("my_computer");
            assertThat(locations.forAgent("bob", "a1")).isEqualTo("my_computer");
            assertThat(locations.forAgent("bob", null)).as("no agent in particular: the company's too").isEqualTo("my_computer");
            locations.setForAgent("bob", "a2", "cloud");
            assertThat(locations.forAgent("bob", "a2")).as("his own choice").isEqualTo("cloud");
            assertThatThrownBy(() -> personal.setDefaultRunOn("moon")).isInstanceOf(IllegalArgumentException.class);
            personal.setDefaultRunOn("cloud");

            assertThat(locations.offlineWait("ada")).as("the company's default").isEqualTo(Duration.ofHours(2));
            personal.setOfflineWaitMinutes(30);
            personal.setOwnOfflineWait("ada", 0);
            assertThat(locations.offlineWait("ada")).as("her own: wait for good").isZero();
            assertThat(locations.offlineWait("bob")).isEqualTo(Duration.ofMinutes(30));
            personal.setOwnOfflineWait("ada", null);
            assertThat(locations.offlineWait("ada")).as("back to the company's").isEqualTo(Duration.ofMinutes(30));
            assertThatThrownBy(() -> personal.setOwnOfflineWait("ada", -1)).isInstanceOf(IllegalArgumentException.class);

            personal.setAllowed(false);
            assertThat(locations.forTask("t1")).as("turned off: the cloud again").isEqualTo("cloud");
            assertThat(locations.forAgent("ada", "a1")).isEqualTo("cloud");
        });
    }

    /**
     * v0.4 §7: its owner's choices hold: set to take work only while idle, a computer in use (or one that can't tell) is
     * passed over, saying so; idle, it takes the run. At most N at once becomes its room for runs.
     */
    @Test
    void anIdleOnlyComputerTakesWorkOnlyWhileIdleAndNoMoreThanItsOwnerLets(@TempDir Path base) throws Exception {
        try (WorkerRegistry registry = new WorkerRegistry()) {
            WorkerService service = new WorkerService(store, registry);
            PersonalWorkerSettings personal = new PersonalWorkerSettings(settings);
            service.setPersonal(bindings, personal);
            WorkspacePlacement placement = new WorkspacePlacement(store, registry);
            placement.setPersonal(personal);
            String code = TenantContext.call(company, () -> {
                personal.setAllowed(true);
                return service.newBindingCode("ada").code();
            });
            String ada = connect(registry, service, code, base);
            String mine = com.superagent.core.worker.WorkerPreferenceStore.MY_COMPUTER;
            TenantContext.run(company, () -> {
                assertThatThrownBy(() -> service.setMyOptions("bob", ada, new WorkerService.PersonalOptions(true, 1)))
                        .as("someone else's").isInstanceOf(com.superagent.core.error.NotFoundException.class);
                service.setMyOptions("ada", ada, new WorkerService.PersonalOptions(true, 1));
                assertThat(store.find(ada).orElseThrow().capacity()).as("at most one at once").isEqualTo(1);
                assertThatThrownBy(() -> placement.place("chats", "s1", "claude", "ada", mine))
                        .as("no word yet whether it's idle").isInstanceOf(MyComputerOfflineException.class)
                        .hasMessageContaining("正在使用中");
            });
            machines.get(ada).b().send(new Message.Heartbeat(0, null, null, null, null, null, false));
            await().atMost(Duration.ofSeconds(5)).until(() -> Boolean.FALSE.equals(registry.lastBeat(ada).map(Message.Heartbeat::idle).orElse(null)));
            TenantContext.run(company, () -> assertThatThrownBy(() -> placement.place("chats", "s2", "claude", "ada", mine))
                    .isInstanceOf(MyComputerOfflineException.class));
            machines.get(ada).b().send(new Message.Heartbeat(0, null, null, null, null, null, true));
            await().atMost(Duration.ofSeconds(5)).until(() -> Boolean.TRUE.equals(registry.lastBeat(ada).map(Message.Heartbeat::idle).orElse(null)));
            String ws = TenantContext.call(company, () -> placement.place("chats", "s3", "claude", "ada", mine));
            assertThat(com.superagent.core.workspace.WorkspaceRef.of(ws).worker()).isEqualTo(ada);
            assertThat(placement.heldByItsOwner(ws)).isFalse();
            machines.get(ada).b().send(new Message.Heartbeat(0, null, null, null, null, null, false));
            await().atMost(Duration.ofSeconds(5)).until(() -> placement.heldByItsOwner(ws)); // in use again: its workspace takes nothing new
            TenantContext.run(company, () -> {
                service.setMyOptions("ada", ada, new WorkerService.PersonalOptions(false, null));
                assertThat(placement.heldByItsOwner(ws)).as("no longer idle-only").isFalse();
                assertThat(store.find(ada).orElseThrow().capacity()).as("back to what it says it can").isGreaterThan(1);
            });
        }
    }
}
