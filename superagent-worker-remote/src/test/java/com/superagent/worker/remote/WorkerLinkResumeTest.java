package com.superagent.worker.remote;

import com.superagent.core.process.LaunchSpec;
import com.superagent.core.process.LaunchedProcess;
import com.superagent.worker.protocol.Channel;
import com.superagent.worker.protocol.Message;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A Worker's resume speaks for the runs from before it came back, never for one started since; one that doesn't come
 * back (its heartbeat stopped past the grace) ends every run it had, so no turn waits on it.
 */
class WorkerLinkResumeTest {

    /** A Worker that accepts every start at once, and keeps what else it's sent. */
    private static Channel accepting(WorkerLink link, List<Message> sent) {
        return new Channel() {
            @Override
            public void send(Message m) {
                sent.add(m);
                if (m instanceof Message.ProcStart s) {
                    Thread.ofVirtual().start(() -> link.receive(new Message.ProcAccepted(s.run(), 1)));
                }
            }

            @Override
            public void close() {
            }
        };
    }

    @Test
    void aRunStartedBeforeTheResumeArrivesIsNotJudgedByIt() throws Exception {
        WorkerLink link = new WorkerLink("w");
        List<Message> sent = new CopyOnWriteArrayList<>();
        link.attach(accepting(link, sent));
        RemoteProcessLauncher launcher = new RemoteProcessLauncher(link);
        LaunchedProcess before = launcher.launch(LaunchSpec.of(List.of("sleep", "60"), Path.of("/tmp")));

        link.detached();
        before.kill(); // asked while it's down: held, sent once it's back
        link.attach(accepting(link, sent));
        LaunchedProcess since = launcher.launch(LaunchSpec.of(List.of("sleep", "60"), Path.of("/tmp")));
        link.receive(new Message.Resume(List.of())); // the Worker had nothing: it came back after a restart

        assertThat(before.alive()).as("from before: ended unseen").isFalse();
        assertThat(before.exitCode()).isEqualTo(-1);
        assertThat(since.alive()).as("started since: not the resume's to judge").isTrue();
        assertThat(sent).anyMatch(m -> m instanceof Message.ProcKill);
    }

    @Test
    void aWorkerThatNeverComesBackEndsItsRunsAsLost() throws Exception {
        WorkerLink link = new WorkerLink("w");
        link.attach(accepting(link, new CopyOnWriteArrayList<>()));
        LaunchedProcess running = new RemoteProcessLauncher(link).launch(LaunchSpec.of(List.of("sleep", "60"), Path.of("/tmp")));
        link.detached();
        assertThat(running.alive()).as("within the grace it may still come back").isTrue();

        link.closed();
        assertThat(running.alive()).isFalse();
        assertThat(running.exitCode()).isEqualTo(RemoteProcess.LOST);
    }

    @Test
    void aDepartedEmployeesDropWaitsForTheConnectionToComeBack() throws Exception {
        WorkerLink link = new WorkerLink("w");
        List<Message> sent = new CopyOnWriteArrayList<>();
        link.attach(accepting(link, sent));
        link.dropUser("acme", "u-1");
        link.detached();
        link.dropUser("acme", "u-2"); // down: held
        link.attach(accepting(link, sent));
        assertThat(sent).containsExactly(new Message.UserDrop("acme", "u-1"), new Message.UserDrop("acme", "u-2"));
    }
}
