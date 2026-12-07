package com.superagent.worker.tck;

import com.superagent.core.process.LaunchSpec;
import com.superagent.core.process.LaunchedProcess;
import com.superagent.core.tenant.TenantContext;
import com.superagent.runtime.process.LocalProcessLauncher;
import com.superagent.runtime.workspace.LocalWorkspaceFiles;
import com.superagent.worker.WorkerSession;
import com.superagent.worker.protocol.Loopback;
import com.superagent.worker.remote.RemoteProcessLauncher;
import com.superagent.worker.remote.WorkerLink;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * v0.4 §11: the control plane restarts while a run goes on on the Worker. The next one's link holds the run it wants
 * back (and ends the one it doesn't); taken back, its output comes again from the start, then on, then its exit.
 */
@DisabledOnOs(OS.WINDOWS)
class TakeBackTest {

    @Test
    void aRunWantedBackIsTakenBackWithAllItsOutputAndOneNotWantedIsEnded(@TempDir Path dir) throws Exception {
        WorkerSession worker = new WorkerSession(new LocalProcessLauncher(null), new LocalWorkspaceFiles());
        worker.spools(dir.resolve("spool"));
        worker.grace(Duration.ofMinutes(1));
        WorkerLink before = new WorkerLink("w");
        Loopback.Pair first = Loopback.join(before, worker);
        before.attach(first.a());
        worker.attach(first.b());
        worker.resume(); // what a Worker says as it registers

        String gated = "echo one; while [ ! -f go ]; do sleep 0.05; done; echo two";
        LaunchedProcess wanted = TenantContext.call("acme", () -> launch(new RemoteProcessLauncher(before),
                LaunchSpec.of(List.of("sh", "-c", gated), dir).key("turn-1.1")));
        LaunchedProcess unwanted = TenantContext.call("acme", () -> launch(new RemoteProcessLauncher(before),
                LaunchSpec.of(List.of("sh", "-c", "echo $$; sleep 60"), dir).key("turn-2.1")));
        BufferedReader out = new BufferedReader(new InputStreamReader(wanted.stdout(), StandardCharsets.UTF_8));
        assertThat(out.readLine()).isEqualTo("one");
        long shell = Long.parseLong(new BufferedReader(new InputStreamReader(unwanted.stdout(), StandardCharsets.UTF_8))
                .readLine().strip());

        first.a().close(); // the control plane went down; the Worker keeps both within its grace

        WorkerLink after = new WorkerLink("w");
        after.adoption(key -> key.equals("turn-1.1"));
        Loopback.Pair second = Loopback.join(after, worker);
        after.attach(second.a());
        worker.attach(second.b());
        worker.resume();

        assertThat(after.holds("turn-1.1")).isTrue();
        assertThat(after.holds("turn-2.1")).isFalse();
        LaunchedProcess taken = TenantContext.call("acme", () -> launch(new RemoteProcessLauncher(after),
                LaunchSpec.of(List.of("sh", "-c", "echo never started"), dir).key("turn-1.1")));
        taken.stdin().write("written again by the turn taking it back".getBytes(StandardCharsets.UTF_8)); // goes nowhere
        BufferedReader again = new BufferedReader(new InputStreamReader(taken.stdout(), StandardCharsets.UTF_8));
        assertThat(again.readLine()).as("from the start").isEqualTo("one");
        Files.writeString(dir.resolve("go"), "");
        assertThat(again.readLine()).as("then on").isEqualTo("two");
        assertThat(taken.waitFor(Duration.ofSeconds(10))).isTrue();
        assertThat(taken.exitCode()).isZero();
        assertThat(Files.exists(dir.resolve("never"))).isFalse();

        long until = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (ProcessHandle.of(shell).map(ProcessHandle::isAlive).orElse(false) && System.nanoTime() < until) {
            Thread.sleep(50);
        }
        assertThat(ProcessHandle.of(shell).map(ProcessHandle::isAlive).orElse(false)).as("not wanted: ended").isFalse();
        second.a().close();
    }

    private static LaunchedProcess launch(RemoteProcessLauncher launcher, LaunchSpec spec) {
        try {
            return launcher.launch(spec);
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }
}
