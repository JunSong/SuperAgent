package com.superagent.runtime.workspace;

import com.superagent.core.worker.CliMachines;
import com.superagent.core.workspace.WorkspaceRef;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** A run with no workspace of its own gets one where its CLI's runs go, gone after it. */
class ScratchTest {

    @Test
    void madeOnItsMachineAndGoneWhenClosed() throws Exception {
        Path dir;
        try (Scratch s = Scratch.open(null, "claude", "test-")) {
            WorkspaceRef ws = WorkspaceRef.of(s.workspace());
            assertThat(ws.isLocal()).as("no Workers: this server").isTrue();
            dir = Path.of(ws.root());
            assertThat(dir.getParent()).isEqualTo(Path.of(System.getProperty("java.io.tmpdir")));
            assertThat(dir).isDirectory();
            Files.writeString(dir.resolve("left.txt"), "by the run");
        }
        assertThat(dir).as("removed, with what the run left").doesNotExist();
    }

    @Test
    void nowhereToMakeItIsNotRunHere() {
        CliMachines none = new CliMachines() {
            @Override public Optional<String> forCli(String cli) { return Optional.empty(); }
            @Override public Optional<String> scratchRoot(String cli) { return Optional.empty(); }
        };
        assertThatThrownBy(() -> Scratch.open(none, "codex", "test-")).isInstanceOf(IOException.class)
                .hasMessageContaining("codex");
    }
}
