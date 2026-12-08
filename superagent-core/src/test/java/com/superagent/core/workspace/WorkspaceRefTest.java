package com.superagent.core.workspace;

import org.junit.jupiter.api.Test;

import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** A workspace's text says which machine it's on, and keeps saying so through path arithmetic. */
class WorkspaceRefTest {

    @Test
    void aPlainPathIsThisMachinesAndAWorkersSaysWhich() {
        WorkspaceRef local = WorkspaceRef.of("/srv/data/workspaces/acme/s1");
        assertThat(local.isLocal()).isTrue();
        assertThat(local.text()).isEqualTo("/srv/data/workspaces/acme/s1");

        WorkspaceRef remote = new WorkspaceRef("w-1", "/home/build/data/workspaces/acme/tasks/s2");
        assertThat(remote.text()).isEqualTo("worker:w-1:/home/build/data/workspaces/acme/tasks/s2");
        assertThat(WorkspaceRef.of(remote.text())).isEqualTo(remote);

        // As a Path it keeps its machine through resolve / getParent, and isn't taken for a local absolute path.
        Path p = Path.of(remote.text()).resolve(".superagent/out.md");
        assertThat(WorkspaceRef.of(p.getParent().getParent().toString())).isEqualTo(remote);
        assertThat(Path.of(remote.text()).isAbsolute()).isFalse();

        // An employee's Windows computer: a drive path, kept with forward slashes.
        WorkspaceRef windows = new WorkspaceRef("pc-1", "C:/Users/cy/.superagent-worker/workspaces/acme/cy/chat/s3");
        assertThat(WorkspaceRef.of(windows.text())).isEqualTo(windows);
        assertThat(WorkspaceRef.of(Path.of(windows.text()).resolve("a.md").getParent().toString())).isEqualTo(windows);
        assertThat(WorkspaceRef.of("worker:pc-1:C:\\Users\\cy\\ws/acme/s4").root()).isEqualTo("C:\\Users\\cy\\ws/acme/s4");

        assertThat(WorkspaceRef.of(null)).isNull();
        assertThatThrownBy(() -> WorkspaceRef.of("worker:w-1:relative")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> WorkspaceRef.of("worker:no-root")).isInstanceOf(IllegalArgumentException.class);
    }
}
