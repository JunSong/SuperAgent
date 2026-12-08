package com.superagent.worker;

import com.superagent.runtime.process.LocalProcessLauncher;
import com.superagent.runtime.workspace.LocalWorkspaceFiles;
import com.superagent.worker.protocol.Message;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/** v0.4 §6 user.drop: an employee who left loses their workspaces on the Worker; no one else does. */
class UserDropTest {

    @Test
    void theirWorkspacesGoAndNothingElse(@TempDir Path workspaces) throws Exception {
        String company = "c-" + java.util.UUID.randomUUID();
        Path theirs = Files.createDirectories(workspaces.resolve(company + "/u-1/chats/s1"));
        Path another = Files.createDirectories(workspaces.resolve(company + "/u-2/tasks/t1"));
        Path noOnes = Files.createDirectories(workspaces.resolve(company + "/chats/s0"));
        WorkerSession session = new WorkerSession(new LocalProcessLauncher(null), new LocalWorkspaceFiles());
        session.workspaces(workspaces);

        session.drop(new Message.UserDrop(company, "chats")); // not an employee's: refused
        session.drop(new Message.UserDrop(company, ".."));
        assertThat(noOnes).exists();

        session.drop(new Message.UserDrop(company, "u-1"));
        assertThat(theirs.getParent().getParent()).doesNotExist();
        assertThat(another).exists();
        assertThat(noOnes).exists();
    }
}
