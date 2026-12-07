package com.superagent.worker.hub;

import com.superagent.core.worker.Worker;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** The control plane runs its own Worker: a new credential each start, started again when it exits, ended on stop. */
class EmbeddedWorkerTest {

    @Test
    void itRunsWithACredentialOfItsOwnIsStartedAgainAndEndsWithTheControlPlane(@TempDir Path dir) throws Exception {
        InMemoryWorkerStore store = new InMemoryWorkerStore();
        try (WorkerRegistry registry = new WorkerRegistry()) {
            WorkerService service = new WorkerService(store, registry);
            // A stand-in Worker program: says how it was started, then waits to be ended.
            Path fake = dir.resolve("worker");
            Files.writeString(fake, String.join("\n", "#!/bin/sh",
                    "n=$(ls '" + dir + "' | grep -c '^run-')",
                    "f='" + dir + "'/run-$n",
                    "{ echo $$; echo \"$SUPERAGENT_WORKER_CREDENTIAL\"; echo \"$*\"; } > $f.tmp",
                    "mv $f.tmp $f", "exec sleep 60", ""));
            fake.toFile().setExecutable(true);
            EmbeddedWorker embedded = new EmbeddedWorker(service, true, fake.toString(), dir.resolve("data").toString(),
                    "off", false);
            embedded.start();
            embedded.startOn(4242);

            List<String> first = await(dir.resolve("run-0"));
            assertThat(first.get(2)).contains("--server http://127.0.0.1:4242", "--exit-with " + ProcessHandle.current().pid(),
                    "--data-dir " + dir.resolve("data"), "--cli-login-all-companies false");
            assertThat(service.authenticate(first.get(1))).map(c -> c.known().id()).contains(WorkerService.EMBEDDED);

            ProcessHandle.of(Long.parseLong(first.get(0))).orElseThrow().destroy(); // it exits unexpectedly
            List<String> second = await(dir.resolve("run-1"));
            assertThat(service.authenticate(second.get(1))).isPresent();
            assertThat(service.authenticate(first.get(1))).as("the credential of an earlier start").isEmpty();
            assertThat(store.list()).hasSize(1);

            embedded.stop();
            assertThat(ProcessHandle.of(Long.parseLong(second.get(0))).map(ProcessHandle::isAlive).orElse(false)).isFalse();

            store.setState(WorkerService.EMBEDDED, Worker.State.REVOKED);
            assertThat(service.embeddedCredential()).as("revoked on the Workers page: not started").isEmpty();
        }
    }

    private static List<String> await(Path file) throws Exception {
        long until = System.nanoTime() + (EmbeddedWorker.FIRST_BACKOFF_SECONDS + 10) * 1_000_000_000L;
        while (!Files.exists(file) && System.nanoTime() < until) {
            Thread.sleep(50);
        }
        return Files.readAllLines(file);
    }
}
