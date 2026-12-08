package com.superagent.worker;

import com.superagent.runtime.process.LocalProcessLauncher;
import com.superagent.runtime.workspace.LocalWorkspaceFiles;
import com.superagent.worker.protocol.Channel;
import com.superagent.worker.protocol.Message;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/** v0.4 §7: an employee's own computer keeps runs where its owner allows, whatever the control plane asks. */
class PersonalMachineTest {

    @Test
    void itKnowsItIsSomeonesOwnFromItsBindingNotFromTheControlPlane(@TempDir Path data) throws Exception {
        assertThat(PersonalMachine.personal(data, "lwr_platform-token")).isFalse();
        assertThat(PersonalMachine.personal(data, "lwb_binding-code")).isTrue();
        assertThat(PersonalMachine.personal(data, null)).as("remembered after the code is used").isTrue();
        assertThat(PersonalMachine.allowedDirs("/a" + File.pathSeparator + " " + File.pathSeparator + "/b/../c"))
                .containsExactly(Path.of("/a"), Path.of("/c"));
        assertThat(PersonalMachine.idleAfter(null)).isEqualTo(Duration.ofMinutes(10));
        assertThat(PersonalMachine.idleAfter("x")).isEqualTo(Duration.ofMinutes(10));
    }

    @Test
    void runsAndWorkspaceCallsOutsideTheAllowedDirectoriesAreRefused(@TempDir Path tmp) throws Exception {
        Path workspaces = Files.createDirectories(tmp.resolve("workspaces"));
        Path repo = Files.createDirectories(tmp.resolve("repo"));
        Path elsewhere = Files.createDirectories(tmp.resolve("private"));
        List<Message> out = new CopyOnWriteArrayList<>();
        WorkerSession session = new WorkerSession(new LocalProcessLauncher(null), new LocalWorkspaceFiles());
        session.attach(new Channel() {
            @Override public void send(Message m) { out.add(m); }
            @Override public void close() { }
        });
        session.confineTo(List.of(workspaces, repo));

        session.receive(new Message.ProcStart("r1", sh(elsewhere)));
        session.receive(new Message.ProcStart("r2", sh(repo.resolve("../private"))));
        session.receive(new Message.ProcStart("r3", sh(repo)));
        session.receive(new Message.WsCall("c1", Message.WsOp.list, new Message.WsRef("w", elsewhere.toString()), "", null, null, null));
        session.receive(new Message.WsCall("c2", Message.WsOp.list, new Message.WsRef("w", workspaces.toString()), "", null, null, null));
        // The platform's look at the whole machine (where a repository really is): fine inside, refused outside.
        // (Its root is "*", which isn't a path on Windows: the path asked for is what's checked.)
        String machine = com.superagent.core.workspace.WorkspaceRef.MACHINE;
        session.receive(new Message.WsCall("c3", Message.WsOp.stat, new Message.WsRef("w", machine), repo.toString(), null, null, null));
        session.receive(new Message.WsCall("c4", Message.WsOp.stat, new Message.WsRef("w", machine), elsewhere.toString(), null, null, null));
        session.receive(new Message.WsCall("c5", Message.WsOp.stat, new Message.WsRef("w", machine), repo + "/../private", null, null, null));
        session.receive(new Message.WsCall("c6", Message.WsOp.realPath, new Message.WsRef("w", machine), repo.toString(), null, null, null));
        session.receive(new Message.WsCall("c7", Message.WsOp.list, new Message.WsRef("w", machine), "", null, null, null));

        await().atMost(Duration.ofSeconds(10)).until(() -> out.stream().filter(m -> m instanceof Message.WsResult).count() == 7
                && out.stream().anyMatch(m -> m instanceof Message.ProcAccepted));
        assertThat(out).filteredOn(m -> m instanceof Message.ProcRejected).extracting(m -> ((Message.ProcRejected) m).run())
                .containsExactlyInAnyOrder("r1", "r2");
        assertThat(out).filteredOn(m -> m instanceof Message.ProcAccepted).extracting(m -> ((Message.ProcAccepted) m).run())
                .containsExactly("r3");
        assertThat(out).filteredOn(m -> m instanceof Message.WsResult r && r.id().equals("c1"))
                .singleElement().satisfies(m -> assertThat(((Message.WsResult) m).error().message()).contains("outside"));
        assertThat(out).filteredOn(m -> m instanceof Message.WsResult r && r.error() == null)
                .extracting(m -> ((Message.WsResult) m).id()).containsExactlyInAnyOrder("c2", "c3", "c6");
    }

    private static Message.ProcSpec sh(Path dir) {
        return new Message.ProcSpec(List.of("sh", "-c", "true"), dir.toString(), null, null, null, false, false, false,
                null, null, null, null, null, null, null);
    }
}
