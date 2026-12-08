package com.superagent.worker.hub;

import com.superagent.core.worker.Worker;
import com.superagent.core.workspace.WorkspaceRef;
import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

class WindowsWorkspacesTest {

    /** A Windows computer reports C:\…: a workspace placed there reads back as that computer's, with forward slashes. */
    @Test
    void aWindowsComputersWorkspacesReadBackAsItsOwn() {
        Worker pc = new Worker("pc-1", Worker.Kind.PERSONAL, "PC", null, 4, Worker.State.ONLINE, "1",
                "{\"workspaces\":\"C:\\\\Users\\\\cy\\\\.superagent-worker\\\\workspaces\"}", Instant.now(), Instant.now(), "acme", "cy");

        String base = WorkspacePlacement.workspacesOf(pc);
        assertThat(base).isEqualTo("C:/Users/cy/.superagent-worker/workspaces");
        WorkspaceRef ref = WorkspaceRef.of(new WorkspaceRef(pc.id(), base + "/acme/cy/chat/s1").text());
        assertThat(ref.worker()).isEqualTo("pc-1");
        assertThat(ref.root()).isEqualTo("C:/Users/cy/.superagent-worker/workspaces/acme/cy/chat/s1");
    }
}
