package com.superagent.worker.tck;

import com.superagent.core.process.LaunchSpec;
import com.superagent.core.process.LaunchedProcess;
import com.superagent.runtime.process.LocalProcessLauncher;
import com.superagent.runtime.workspace.LocalWorkspaceFiles;
import com.superagent.worker.WorkerSession;
import com.superagent.worker.protocol.Channel;
import com.superagent.worker.protocol.Loopback;
import com.superagent.worker.protocol.Message;
import com.superagent.worker.remote.RemoteProcessLauncher;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/** The protocol's own rules, beyond what the interfaces say: idempotent starts, the Worker's timeout, a lost link. */
@DisabledOnOs(OS.WINDOWS)
class ProtocolRulesTest {

    /** A bare control plane: sends what it's told, keeps what comes back. */
    private static final class Plane implements AutoCloseable {
        final BlockingQueue<Message> in = new LinkedBlockingQueue<>();
        final Channel out;

        Plane() {
            WorkerSession worker = new WorkerSession(new LocalProcessLauncher(null), new LocalWorkspaceFiles());
            Loopback.Pair pair = Loopback.join(in::add, worker);
            worker.attach(pair.b());
            out = pair.a();
        }

        <T extends Message> T next(Class<T> type) throws InterruptedException {
            while (true) {
                Message m = in.poll(20, TimeUnit.SECONDS);
                assertThat(m).as("a " + type.getSimpleName()).isNotNull();
                if (type.isInstance(m)) {
                    return type.cast(m);
                }
            }
        }

        @Override
        public void close() {
            out.close();
        }
    }

    private static Message.ProcSpec sh(String script, Path dir, Long timeoutMillis) {
        return new Message.ProcSpec(List.of("sh", "-c", script), dir.toString(), null, null, null, false, false, false,
                null, null, null, null, timeoutMillis, null, null);
    }

    @Test
    void aRunIdStartsOnceAndASecondStartIsRefusedNotRun(@TempDir Path dir) throws Exception {
        try (Plane plane = new Plane()) {
            plane.out.send(new Message.ProcStart("r1", sh("echo once >> runs.txt", dir, null)));
            assertThat(plane.next(Message.ProcAccepted.class).run()).isEqualTo("r1");
            plane.next(Message.ProcExit.class);
            plane.out.send(new Message.ProcStart("r1", sh("echo once >> runs.txt", dir, null)));
            assertThat(plane.next(Message.ProcRejected.class).error().code()).isEqualTo(Message.ErrorCode.duplicate);
            assertThat(java.nio.file.Files.readString(dir.resolve("runs.txt"))).isEqualTo("once\n");
        }
    }

    @Test
    void theWorkerEndsARunAtItsTimeoutAndSaysSoAfterAllItsOutput(@TempDir Path dir) throws Exception {
        try (Plane plane = new Plane()) {
            plane.out.send(new Message.ProcStart("r2", sh("echo started; sleep 30", dir, 300L)));
            plane.next(Message.ProcAccepted.class);
            Message.ProcOutput first = plane.next(Message.ProcOutput.class);
            assertThat(first.seq()).isEqualTo(1);
            Message.ProcExit exit = plane.next(Message.ProcExit.class);
            assertThat(exit.reason()).isEqualTo(Message.ExitReason.timeout);
            assertThat(exit.lastSeq()).isEqualTo(1);
        }
    }

    @Test
    void aLinkLostForGoodEndsTheRunOnTheWorkerAfterItsGraceAndLeavesItsOutcomeUnknownHere(@TempDir Path dir) throws Exception {
        OverTheProtocol wire = new OverTheProtocol();
        wire.worker.grace(Duration.ofMillis(300)); // what the control plane says when it registers it
        LaunchedProcess p = new RemoteProcessLauncher(wire.link)
                .launch(LaunchSpec.of(List.of("sh", "-c", "echo $$; sleep 30"), dir));
        long shell = Long.parseLong(new BufferedReader(new InputStreamReader(p.stdout(), StandardCharsets.UTF_8)).readLine().strip());
        wire.close();
        assertThat(p.waitFor(Duration.ofSeconds(10))).isTrue();
        assertThat(p.exitCode()).as("unknown, not a failure code").isEqualTo(-1);
        assertThat(p.stdout().read()).isEqualTo(-1);
        long until = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (ProcessHandle.of(shell).map(ProcessHandle::isAlive).orElse(false) && System.nanoTime() < until) {
            Thread.sleep(50);
        }
        assertThat(ProcessHandle.of(shell).map(ProcessHandle::isAlive).orElse(false)).as("ended on the Worker after the grace")
                .isFalse();
    }
}
