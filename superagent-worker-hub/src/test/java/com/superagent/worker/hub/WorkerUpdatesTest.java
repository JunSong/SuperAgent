package com.superagent.worker.hub;

import com.superagent.worker.protocol.Message;
import com.superagent.worker.remote.Transfers;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class WorkerUpdatesTest {

    @Test
    void aWorkerRunningAnotherProgramIsOfferedTheOneCarriedOnlyItsOwnFetch(@TempDir Path dir) throws Exception {
        Path jar = Files.writeString(dir.resolve("superagent-worker.jar"), "the program, release 2");
        String carried = WorkerProgram.sha256(jar);
        List<String> offeredTo = new ArrayList<>();
        Transfers transfers = new Transfers() {
            @Override public String offer(String worker, InputStream content) {
                offeredTo.add(worker);
                return HttpTransfers.PATH + "t-" + offeredTo.size();
            }
            @Override public Incoming expect(String worker) {
                throw new UnsupportedOperationException();
            }
        };
        WorkerUpdates updates = new WorkerUpdates(new WorkerProgram(jar.toString()), transfers);

        Message.Update u = updates.offerFor("w1", Map.of(WorkerUpdates.BUILD, "0".repeat(64))).orElseThrow();
        assertThat(u.sha256()).isEqualTo(carried);
        assertThat(u.size()).isEqualTo(Files.size(jar));
        assertThat(u.path()).startsWith(HttpTransfers.PATH);
        assertThat(offeredTo).containsExactly("w1"); // a slot only w1's credential takes

        assertThat(updates.offerFor("w1", Map.of(WorkerUpdates.BUILD, carried))).as("already on it").isEmpty();
        assertThat(updates.offerFor("w2", Map.of("version", "0.1.0"))).as("no build: older, replaced by hand").isEmpty();
        assertThat(new WorkerUpdates(new WorkerProgram(""), transfers).offerFor("w1", Map.of(WorkerUpdates.BUILD, "0".repeat(64))))
                .as("a server without the program offers nothing").isEmpty();

        Files.writeString(jar, "the program, release 3"); // a new release laid down: worked out again
        Files.setLastModifiedTime(jar, java.nio.file.attribute.FileTime.from(java.time.Instant.now().plusSeconds(60)));
        assertThat(updates.offerFor("w1", Map.of(WorkerUpdates.BUILD, carried)).orElseThrow().sha256())
                .isEqualTo(WorkerProgram.sha256(jar)).isNotEqualTo(carried);
    }
}
