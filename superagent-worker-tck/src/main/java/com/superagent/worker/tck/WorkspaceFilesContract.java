package com.superagent.worker.tck;

import com.superagent.core.workspace.WorkspaceFiles;
import com.superagent.core.workspace.WorkspaceRef;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * What every {@link WorkspaceFiles} must do, wherever the workspace is: its files are read and written inside it and
 * nowhere else, and a link left in it leads nowhere. An implementation's test extends this.
 */
@DisabledOnOs(OS.WINDOWS)
public abstract class WorkspaceFilesContract {

    protected abstract WorkspaceFiles files();

    /** A new workspace, created. */
    protected abstract WorkspaceRef newWorkspace() throws IOException;

    /** Puts a symbolic link at {@code path} in {@code ws} pointing to {@code target} (an absolute path there). */
    protected abstract void link(WorkspaceRef ws, String path, String target) throws IOException;

    /** An existing file outside every workspace, as an absolute path on that machine. */
    protected abstract String fileOutside() throws IOException;

    private static InputStream text(String s) {
        return new ByteArrayInputStream(s.getBytes(StandardCharsets.UTF_8));
    }

    private String read(WorkspaceRef ws, String path) throws IOException {
        return new String(files().read(ws, path), StandardCharsets.UTF_8);
    }

    @Test
    void filesAreWrittenReadListedPlacedAndDeleted() throws Exception {
        WorkspaceRef ws = newWorkspace();
        files().write(ws, "notes/a.md", "hi".getBytes(StandardCharsets.UTF_8));
        assertThat(read(ws, "notes/a.md")).isEqualTo("hi");
        assertThat(read(ws, ws.path("notes/a.md"))).as("absolute within it").isEqualTo("hi");
        assertThat(files().stat(ws, "notes").orElseThrow().directory()).isTrue();
        assertThat(files().stat(ws, "notes/a.md").orElseThrow().size()).isEqualTo(2);
        assertThat(files().stat(ws, "nope")).isEmpty();
        assertThat(files().list(ws, "notes")).containsExactly("a.md");
        assertThat(files().list(ws, "nope")).isEmpty();

        files().write(ws, "notes/a.md", "again".getBytes(StandardCharsets.UTF_8));
        assertThat(read(ws, "notes/a.md")).as("replaced").isEqualTo("again");

        assertThat(files().place(ws, "uploads", "r.pdf", text("1"))).isEqualTo("uploads/r.pdf");
        assertThat(files().place(ws, "uploads", "r.pdf", text("2"))).isEqualTo("uploads/r (2).pdf");
        assertThat(files().place(ws, "uploads", "../r.pdf", text("3"))).as("a name, not a path").isEqualTo("uploads/r (3).pdf");

        files().mkdirs(ws, "a/b/c");
        assertThat(files().stat(ws, "a/b/c").orElseThrow().directory()).isTrue();
        files().delete(ws, "uploads");
        files().delete(ws, "missing");
        assertThat(files().stat(ws, "uploads")).isEmpty();
    }

    @Test
    void nothingOutsideTheWorkspaceIsReachedNotEvenThroughALink() throws Exception {
        WorkspaceRef ws = newWorkspace();
        String outside = fileOutside();
        link(ws, "key", outside);
        link(ws, "up", outside.substring(0, outside.lastIndexOf('/')));
        for (String path : new String[] {"../x", outside, "key", "up/" + outside.substring(outside.lastIndexOf('/') + 1)}) {
            assertThatThrownBy(() -> files().read(ws, path)).as(path).isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> files().write(ws, "up/planted", text("x"))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> files().place(ws, "up", "planted", text("x"))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> files().realPath(ws, "key")).isInstanceOf(IllegalArgumentException.class);

        files().delete(ws, "key"); // the link itself goes, what it points to stays
        assertThat(files().stat(ws, "key")).isEmpty();
        assertThat(files().stat(WorkspaceRef.machine(), outside)).isPresent();
    }

    @Test
    void realPathsFollowLinksInsideTheWorkspace() throws Exception {
        WorkspaceRef ws = newWorkspace();
        files().mkdirs(ws, "repo");
        link(ws, "alias", ws.path("repo"));
        String real = files().realPath(ws, "repo").orElseThrow();
        assertThat(files().realPath(ws, "alias")).contains(real);
        assertThat(files().realPath(ws, "missing")).isEmpty();
    }

    @Test
    void theWholeMachineIsOnlyLookedAt() throws Exception {
        WorkspaceRef ws = newWorkspace();
        files().write(ws, "f.txt", "x".getBytes(StandardCharsets.UTF_8));
        WorkspaceRef machine = WorkspaceRef.machine();
        String file = ws.path("f.txt");
        assertThat(files().stat(machine, file).orElseThrow().directory()).isFalse();
        assertThat(new String(files().read(machine, file), StandardCharsets.UTF_8)).isEqualTo("x");
        assertThat(files().list(machine, ws.root())).contains("f.txt");
        assertThatThrownBy(() -> files().stat(machine, "relative/path")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> files().write(machine, file, text("y"))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> files().mkdirs(machine, ws.path("new"))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> files().delete(machine, file)).isInstanceOf(IllegalArgumentException.class);
        assertThat(new String(files().read(ws, "f.txt"), StandardCharsets.UTF_8)).isEqualTo("x");
    }
}
