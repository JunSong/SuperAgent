package com.superagent.worker.hub;

import com.superagent.core.process.LaunchSpec;
import com.superagent.core.process.LaunchedProcess;
import com.superagent.core.tenant.TenantContext;
import com.superagent.core.workspace.WorkspaceRef;
import com.superagent.core.worker.WorkerStore;
import com.superagent.runtime.process.LocalProcessLauncher;
import com.superagent.runtime.workspace.LocalWorkspaceFiles;
import com.superagent.worker.WorkerSession;
import com.superagent.worker.protocol.Loopback;
import com.superagent.worker.protocol.Message;
import com.superagent.worker.protocol.Wire;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** A run outlives a dropped connection: back within the grace it goes on where it was; not back, it ends unseen. */
@DisabledOnOs(OS.WINDOWS)
class ResumeTest {

    private final InMemoryWorkerStore store = new InMemoryWorkerStore();

    /** Connects {@code machine} as the Worker {@code owner}: a new connection each time, the same machine. */
    private static Loopback.Pair connect(WorkerService.Caller owner, WorkerRegistry registry, WorkerService service,
                                         WorkerSession machine) throws InterruptedException {
        WorkerConnection conn = new WorkerConnection(owner, service, registry);
        Loopback.Pair pair = Loopback.join(conn, machine);
        conn.attach(pair.a());
        machine.attach(pair.b());
        pair.b().send(new Message.Register("w", Wire.MAJOR, Wire.MINOR, List.of(), Map.of()));
        for (int i = 0; i < 1000 && registry.link(owner.known().id()).isEmpty(); i++) {
            Thread.sleep(10);
        }
        machine.resume(); // what the Worker does once registered
        return pair;
    }

    private record Started(WorkerService.Caller owner, WorkerService service, Loopback.Pair connection, LaunchedProcess process, BufferedReader out) {
    }

    private Started start(WorkerRegistry registry, WorkerSession machine, Path dir, String script) throws Exception {
        WorkerService service = new WorkerService(store, registry);
        WorkerService.Registered c = service.register("w", Map.of(), "1.6");
        WorkerService.Caller owner = service.authenticate(c.credential()).orElseThrow();
        Loopback.Pair connection = connect(owner, registry, service, machine);
        LaunchedProcess p = TenantContext.callChecked("acme", () -> new Routing(registry).launcher()
                .launch(LaunchSpec.in(new WorkspaceRef(c.worker().id(), dir.toString()), List.of("sh", "-c", script)).tracked(false)));
        return new Started(owner, service, connection, p, new BufferedReader(new InputStreamReader(p.stdout(), StandardCharsets.UTF_8)));
    }

    @Test
    void backWithinTheGraceTheRunGoesOnWhereItWasWithNothingLostOrTwice(@TempDir Path dir) throws Exception {
        try (WorkerRegistry registry = new WorkerRegistry(Duration.ofSeconds(30), Duration.ofSeconds(10))) {
            WorkerSession machine = new WorkerSession(new LocalProcessLauncher(null), new LocalWorkspaceFiles());
            machine.grace(Duration.ofSeconds(10));
            Started s = start(registry, machine, dir, "for i in 1 2 3 4 5 6; do echo $i; sleep 0.3; done; exit 4");
            assertThat(s.out().readLine()).isEqualTo("1");

            s.connection().a().close(); // the connection drops
            Thread.sleep(800);          // the run goes on printing meanwhile
            connect(s.owner(), registry, s.service(), machine);

            List<String> rest = new ArrayList<>();
            for (String line; (line = s.out().readLine()) != null; ) {
                rest.add(line);
            }
            assertThat(rest).containsExactly("2", "3", "4", "5", "6");
            assertThat(s.process().waitFor(Duration.ofSeconds(10))).isTrue();
            assertThat(s.process().exitCode()).isEqualTo(4);
        }
    }

    @Test
    void notBackWithinTheGraceTheRunEndsThereAndItsOutcomeIsUnknownHere(@TempDir Path dir) throws Exception {
        try (WorkerRegistry registry = new WorkerRegistry(Duration.ofSeconds(30), Duration.ofMillis(500))) {
            WorkerSession machine = new WorkerSession(new LocalProcessLauncher(null), new LocalWorkspaceFiles());
            machine.grace(Duration.ofMillis(500));
            Started s = start(registry, machine, dir, "echo $$; sleep 30");
            long shell = Long.parseLong(s.out().readLine().strip());

            s.connection().a().close(); // and it never comes back

            assertThat(s.process().waitFor(Duration.ofSeconds(10))).isTrue();
            assertThat(s.process().exitCode()).as("unknown, not a failure code").isEqualTo(-1);
            for (int i = 0; i < 100 && ProcessHandle.of(shell).map(ProcessHandle::isAlive).orElse(false); i++) {
                Thread.sleep(50);
            }
            assertThat(ProcessHandle.of(shell).map(ProcessHandle::isAlive).orElse(false)).as("ended on the Worker").isFalse();
        }
    }

    @Test
    void afterTheControlPlaneRestartsARunNothingWaitsForIsEndedOnTheWorker(@TempDir Path dir) throws Exception {
        try (WorkerRegistry before = new WorkerRegistry(Duration.ofSeconds(30), Duration.ofSeconds(30));
             WorkerRegistry after = new WorkerRegistry(Duration.ofSeconds(30), Duration.ofSeconds(30))) {
            WorkerSession machine = new WorkerSession(new LocalProcessLauncher(null), new LocalWorkspaceFiles());
            machine.grace(Duration.ofSeconds(30));
            Started s = start(before, machine, dir, "echo $$; sleep 30");
            long shell = Long.parseLong(s.out().readLine().strip());

            s.connection().a().close(); // the control plane goes away; the run goes on on the Worker
            Thread.sleep(300);
            assertThat(ProcessHandle.of(shell).map(ProcessHandle::isAlive).orElse(false)).isTrue();
            connect(s.owner(), after, s.service(), machine); // a new one: nothing there waits for that run

            for (int i = 0; i < 100 && ProcessHandle.of(shell).map(ProcessHandle::isAlive).orElse(false); i++) {
                Thread.sleep(50);
            }
            assertThat(ProcessHandle.of(shell).map(ProcessHandle::isAlive).orElse(false)).as("ended on the Worker").isFalse();
        }
    }
}
