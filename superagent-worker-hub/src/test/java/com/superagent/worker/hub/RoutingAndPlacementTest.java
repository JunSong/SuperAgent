package com.superagent.worker.hub;

import com.superagent.core.error.BusyException;
import com.superagent.core.process.LaunchSpec;
import com.superagent.core.process.LaunchedProcess;
import com.superagent.core.process.ProcessLauncher;
import com.superagent.core.tenant.TenantContext;
import java.util.Optional;
import com.superagent.core.workspace.WorkspaceFiles;
import com.superagent.core.workspace.WorkspaceRef;
import com.superagent.runtime.process.LocalProcessLauncher;
import com.superagent.runtime.workspace.LocalWorkspaceFiles;
import com.superagent.worker.WorkerSession;
import com.superagent.worker.protocol.Loopback;
import com.superagent.worker.protocol.Message;
import com.superagent.worker.protocol.Wire;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Each run and workspace call goes to its machine, never this one; a new workspace goes on a Worker. */
class RoutingAndPlacementTest {

    private final InMemoryWorkerStore store = new InMemoryWorkerStore();

    /** A Worker connected in memory and registered, reporting {@code clis}, a place for workspaces and run-scratch. */
    private String online(WorkerRegistry registry, Path base, String... clis) throws Exception {
        return online(registry, base, Map.of("capabilities", List.of("run-scratch")), clis).id();
    }

    private record Online(String id, Loopback.Pair pair) {
    }

    private Online online(WorkerRegistry registry, Path base, Map<String, Object> more, String... clis) throws Exception {
        WorkerService service = new WorkerService(store, registry);
        WorkerService.Registered c = service.register("w", Map.of(), "1." + Wire.MINOR);
        WorkerConnection conn = new WorkerConnection(service.authenticate(c.credential()).orElseThrow(), service, registry);
        WorkerSession machine = new WorkerSession(new LocalProcessLauncher(null), new LocalWorkspaceFiles());
        Loopback.Pair pair = Loopback.join(conn, machine);
        conn.attach(pair.a());
        machine.attach(pair.b());
        Map<String, Object> info = new java.util.HashMap<>(more);
        info.put("clis", List.of(clis));
        info.put("workspaces", base.toString());
        pair.b().send(new Message.Register("w", Wire.MAJOR, Wire.MINOR, List.of(), info));
        for (int i = 0; i < 100 && registry.link(c.worker().id()).isEmpty(); i++) {
            Thread.sleep(20);
        }
        return new Online(c.worker().id(), pair);
    }

    @Test
    void nothingIsDoneHereAndNothingFallsBack(@TempDir Path tmp) throws Exception {
        try (WorkerRegistry registry = new WorkerRegistry()) {
            Routing routing = new Routing(registry);
            WorkspaceFiles files = routing.files();
            ProcessLauncher launcher = routing.launcher();
            WorkspaceRef here = WorkspaceRef.of(Files.createDirectories(tmp.resolve("ws")).toString());
            LaunchSpec echo = LaunchSpec.of(List.of("sh", "-c", "echo hi"), tmp).tracked(false);

            TenantContext.callChecked("acme", () -> {
                assertThatThrownBy(() -> launcher.launch(echo)).isInstanceOf(IOException.class)
                        .hasMessageContaining("控制面不在本机").hasMessageContaining("sh");
                assertThatThrownBy(() -> files.write(here, "a.txt", "x".getBytes(StandardCharsets.UTF_8)))
                        .isInstanceOf(IOException.class).hasMessageContaining("控制面不在本机");
                return null;
            });
            assertThatThrownBy(() -> launcher.launch(echo)).as("nor the platform's own (no company)")
                    .isInstanceOf(IOException.class).hasMessageContaining("控制面不在本机");
        }
    }

    @Test
    void runsAndFilesGoToTheirMachineAndNowhereElse(@TempDir Path tmp) throws Exception {
        try (WorkerRegistry registry = new WorkerRegistry()) {
            String worker = online(registry, tmp, "claude");
            Routing routing = new Routing(registry);
            WorkspaceFiles files = routing.files();
            ProcessLauncher launcher = routing.launcher();
            Path there = Files.createDirectories(tmp.resolve("ws"));
            WorkspaceRef remote = new WorkspaceRef(worker, there.toString());

            TenantContext.callChecked("acme", () -> {
                files.write(remote, "a.txt", "from afar".getBytes(StandardCharsets.UTF_8));
                LaunchedProcess p = launcher.launch(LaunchSpec.in(remote, List.of("sh", "-c", "pwd; cat a.txt")).tracked(false));
                String out = new String(p.stdout().readAllBytes(), StandardCharsets.UTF_8);
                assertThat(p.waitFor(Duration.ofSeconds(10))).isTrue();
                assertThat(out).isEqualTo(there.toRealPath() + "\nfrom afar");
                assertThatThrownBy(() -> files.read(new WorkspaceRef("gone", there.toString()), "a.txt"))
                        .isInstanceOf(IOException.class).hasMessageContaining("isn't connected");
                return null;
            });
            // A shared Worker: another company's runs go there too, but never outside a company.
            assertThat(TenantContext.callChecked("beta", () -> files.read(remote, "a.txt"))).isNotEmpty();
            assertThatThrownBy(() -> files.read(remote, "a.txt")).isInstanceOf(IOException.class)
                    .hasMessageContaining("outside a company");
            // A run named for a Worker is never started here by mistake.
            assertThatThrownBy(() -> new LocalProcessLauncher(null).launch(LaunchSpec.in(remote, List.of("true"))))
                    .isInstanceOf(IOException.class);
        }
    }

    @Test
    void aNewWorkspaceGoesOnAWorkerAndOnlyOneOnAConnectedWorkerIsUsed(@TempDir Path tmp) throws Exception {
        try (WorkerRegistry registry = new WorkerRegistry()) {
            WorkspacePlacement placement = new WorkspacePlacement(store, registry);
            TenantContext.callChecked("acme", () -> {
                assertThatThrownBy(() -> placement.place("tasks", "s1", "claude")).as("no Worker: nowhere, not here")
                        .isInstanceOf(BusyException.class).hasMessageContaining("没有在线的执行机器");
                assertThat(placement.forCli("claude")).isEmpty();
                assertThat(placement.scratchRoot("claude")).isEmpty();
                return null;
            });
            String worker = online(registry, tmp.resolve("w"), "claude", "git");
            TenantContext.callChecked("acme", () -> {
                String placed = placement.place("tasks", "s1", "claude");
                assertThat(placed).isEqualTo("worker:" + worker + ":" + tmp.resolve("w") + "/acme/tasks/s1");
                // v0.4 §3: an employee's runs go under their own directory on the Worker; any username gives a safe one.
                assertThat(placement.place("chats", "c1", null, "bob")).endsWith("/acme/bob/chats/c1");
                assertThat(placement.place("chats", "c2", null, "张三")).matches(".*/acme/u-[0-9a-f]{16}/chats/c2")
                        .contains(WorkspacePlacement.person("张三"));
                assertThat(WorkspacePlacement.person("../etc")).startsWith("u-");
                assertThatThrownBy(() -> placement.place("tasks", "s2", "codex")).as("it has no codex")
                        .isInstanceOf(BusyException.class);
                assertThat(placement.forCli("claude")).contains(worker);
                assertThat(placement.forCli("codex")).isEmpty();
                assertThat(placement.scratchRoot("claude")).as("a run with no workspace goes where its CLI's runs go")
                        .contains("worker:" + worker + ":" + tmp.resolve("w") + "/acme/scratch");
                assertThat(placement.usable(placed)).isTrue();
                assertThat(placement.usable("worker:gone:/x")).isFalse();
                assertThat(placement.usable(tmp.resolve("acme/s1").toString())).as("one on this server, from before")
                        .isFalse();
                assertThat(placement.forCode(null, "claude").worker()).isEqualTo(worker);
                assertThatThrownBy(() -> placement.forCode("/srv/code/app", "claude")).as("no shared Worker holds a local repository")
                        .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("我的电脑");
                return null;
            });
        }
    }

    @Test
    void aWorkerThatCantRunChecksGetsNone(@TempDir Path tmp) throws Exception {
        try (WorkerRegistry registry = new WorkerRegistry()) {
            WorkspacePlacement placement = new WorkspacePlacement(store, registry);
            online(registry, tmp.resolve("w"), Map.of(), "claude");
            TenantContext.callChecked("acme", () -> {
                assertThat(placement.forCli("claude")).as("its runs go there: a check elsewhere would say nothing of them")
                        .isEmpty();
                return null;
            });
        }
    }

    @Test
    void aNewWorkspaceGoesToTheWorkerWithTheMostRoomLeft(@TempDir Path tmp) throws Exception {
        try (WorkerRegistry registry = new WorkerRegistry()) {
            WorkspacePlacement placement = new WorkspacePlacement(store, registry);
            Online small = online(registry, tmp.resolve("small"), Map.of("capacity", 2), "claude");
            Online big = online(registry, tmp.resolve("big"), Map.of("capacity", 8), "claude");
            big.pair().b().send(new Message.Heartbeat(5)); // 3 left, against the small one's 2
            for (int i = 0; i < 100 && registry.running(big.id()) != 5; i++) {
                Thread.sleep(20);
            }
            TenantContext.callChecked("acme", () -> {
                assertThat(placement.place("tasks", "t1", "claude")).startsWith("worker:" + big.id() + ":");
                return null;
            });
            big.pair().b().send(new Message.Heartbeat(7)); // 1 left
            for (int i = 0; i < 100 && registry.running(big.id()) != 7; i++) {
                Thread.sleep(20);
            }
            TenantContext.callChecked("acme", () -> {
                assertThat(placement.place("tasks", "t2", "claude")).startsWith("worker:" + small.id() + ":");
                return null;
            });
        }
    }

    /** v0.4 §5: an employee's runs go to their preferred Worker while it has room; full, elsewhere, which is preferred now. */
    @Test
    void anEmployeesWorkGoesToTheirPreferredWorkerWhileItHasRoom(@TempDir Path tmp) throws Exception {
        try (WorkerRegistry registry = new WorkerRegistry()) {
            WorkspacePlacement placement = new WorkspacePlacement(store, registry);
            Map<String, String> kept = new java.util.concurrent.ConcurrentHashMap<>();
            placement.setPreferences(new com.superagent.core.worker.WorkerPreferenceStore() {
                @Override public Optional<String> find(String user, String runOn) {
                    return Optional.ofNullable(kept.get(TenantContext.require() + "/" + user + "/" + runOn));
                }
                @Override public void save(String user, String runOn, String worker, java.time.Instant at) {
                    kept.put(TenantContext.require() + "/" + user + "/" + runOn, worker);
                }
            });
            Online small = online(registry, tmp.resolve("small"), Map.of("capacity", 2), "claude");
            Online big = online(registry, tmp.resolve("big"), Map.of("capacity", 8), "claude");
            TenantContext.callChecked("acme", () -> {
                kept.put("acme/u1/cloud", small.id());
                assertThat(placement.place("chats", "c1", null, "u1")).as("theirs, though the other has more room")
                        .startsWith("worker:" + small.id() + ":");
                assertThat(placement.place("chats", "c2", null, "u2")).as("no preference: the most room")
                        .startsWith("worker:" + big.id() + ":");
                assertThat(kept).containsEntry("acme/u2/cloud", big.id());
                return null;
            });
            small.pair().b().send(new Message.Heartbeat(2)); // full
            for (int i = 0; i < 100 && registry.running(small.id()) != 2; i++) {
                Thread.sleep(20);
            }
            TenantContext.callChecked("acme", () -> {
                assertThat(placement.place("tasks", "t1", "claude", "u1")).startsWith("worker:" + big.id() + ":");
                assertThat(kept).as("preferred now").containsEntry("acme/u1/cloud", big.id());
                assertThat(placement.place("chats", "c3", null)).as("no one's: no preference kept")
                        .startsWith("worker:" + big.id() + ":");
                return null;
            });
            assertThat(kept).hasSize(2);
        }
    }

    /** v0.4 §5: a Worker without strong isolation busy with one company: another company's new work goes elsewhere. */
    @Test
    void anotherCompanysNewWorkGoesToAWorkerNotBusyWithThisOne(@TempDir Path tmp) throws Exception {
        try (WorkerRegistry registry = new WorkerRegistry()) {
            WorkspacePlacement placement = new WorkspacePlacement(store, registry);
            Online small = online(registry, tmp.resolve("small"), Map.of("capacity", 2), "claude");
            Online big = online(registry, tmp.resolve("big"), Map.of("capacity", 8), "claude");
            Files.createDirectories(tmp.resolve("big/acme"));
            com.superagent.core.process.LaunchedProcess acme = TenantContext.callChecked("acme", () ->
                    new com.superagent.worker.remote.RemoteProcessLauncher(registry.link(big.id()).orElseThrow())
                            .launch(LaunchSpec.of(List.of("sh", "-c", "sleep 30"), tmp.resolve("big/acme")).tracked(false)));
            try {
                TenantContext.callChecked("acme", () -> {
                    assertThat(placement.place("chats", "a1", null)).as("its own company's there: the most room")
                            .startsWith("worker:" + big.id() + ":");
                    return null;
                });
                TenantContext.callChecked("beta", () -> {
                    assertThat(placement.place("chats", "b1", null)).as("busy with acme: the other one")
                            .startsWith("worker:" + small.id() + ":");
                    return null;
                });
            } finally {
                acme.kill();
            }
        }
    }
}
