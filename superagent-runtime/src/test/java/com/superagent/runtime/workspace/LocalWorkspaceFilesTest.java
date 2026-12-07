package com.superagent.runtime.workspace;

import com.superagent.core.workspace.WorkspaceRef;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** A workspace's files can be read and written inside it, and nowhere else. */
class LocalWorkspaceFilesTest {

    private final LocalWorkspaceFiles files = new LocalWorkspaceFiles();

    @Test
    void filesAreWrittenReadListedPlacedAndDeletedInsideTheWorkspace(@TempDir Path dir) throws Exception {
        WorkspaceRef ws = WorkspaceRef.local(dir.resolve("ws").toString());
        files.ensure(ws);
        files.write(ws, "notes/a.md", "hi".getBytes(StandardCharsets.UTF_8));
        assertThat(new String(files.read(ws, "notes/a.md"), StandardCharsets.UTF_8)).isEqualTo("hi");
        assertThat(files.read(ws, ws.path("notes/a.md"))).hasSize(2); // absolute within it is fine too
        assertThat(files.stat(ws, "notes").orElseThrow().directory()).isTrue();
        assertThat(files.stat(ws, "notes/a.md").orElseThrow().size()).isEqualTo(2);
        assertThat(files.stat(ws, "nope")).isEmpty();
        assertThat(files.list(ws, "notes")).containsExactly("a.md");

        assertThat(files.place(ws, "uploads", "r.pdf", stream("1"))).isEqualTo("uploads/r.pdf");
        assertThat(files.place(ws, "uploads", "../r.pdf", stream("2"))).isEqualTo("uploads/r (2).pdf");

        files.delete(ws, "uploads");
        assertThat(files.stat(ws, "uploads")).isEmpty();
        assertThat(ws.path("notes/a.md")).isEqualTo(dir.resolve("ws").resolve("notes/a.md").toString());
    }

    @Test
    void nothingOutsideTheWorkspaceOrBehindALinkIsReached(@TempDir Path dir) throws Exception {
        Path outside = Files.writeString(dir.resolve("secret.key"), "k");
        WorkspaceRef ws = WorkspaceRef.local(dir.resolve("ws").toString());
        files.ensure(ws);
        Files.createSymbolicLink(dir.resolve("ws").resolve("link"), dir);
        Files.createSymbolicLink(dir.resolve("ws").resolve("key"), outside);

        for (String p : new String[] {"../secret.key", outside.toString(), "link/secret.key", "key"}) {
            assertThatThrownBy(() -> files.read(ws, p)).as(p).isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> files.write(ws, "link/x", stream("x"))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> files.place(ws, "link", "x", stream("x"))).isInstanceOf(IllegalArgumentException.class);
        assertThat(Files.exists(dir.resolve("x"))).isFalse();
        files.delete(ws, "key"); // a link is removed itself, what it points to stays
        assertThat(dir.resolve("ws/key")).doesNotExist();
        assertThat(outside).exists();
        assertThatThrownBy(() -> files.read(ws, "notes")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void realPathsFollowLinksButStayInsideAndTheMachineIsOnlyRead(@TempDir Path dir) throws Exception {
        Path repo = Files.createDirectories(dir.resolve("code/repo"));
        Files.createSymbolicLink(dir.resolve("code/alias"), repo);
        WorkspaceRef code = WorkspaceRef.local(dir.resolve("code").toString());
        assertThat(files.realPath(code, "alias")).contains(repo.toRealPath().toString());
        assertThat(files.realPath(code, "missing")).isEmpty();
        Files.createSymbolicLink(dir.resolve("code/out"), dir);
        assertThatThrownBy(() -> files.realPath(code, "out")).isInstanceOf(IllegalArgumentException.class);

        WorkspaceRef machine = WorkspaceRef.machine();
        assertThat(files.realPath(machine, dir.resolve("code/alias").toString())).contains(repo.toRealPath().toString());
        assertThat(files.stat(machine, dir.resolve("code/alias").toString()).orElseThrow().directory()).isTrue();
        assertThatThrownBy(() -> files.stat(machine, "relative")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> files.write(machine, dir.resolve("x").toString(), stream("x")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> files.mkdirs(machine, dir.resolve("y").toString())).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> files.delete(machine, repo.toString())).isInstanceOf(IllegalArgumentException.class);
        assertThat(repo).exists();
    }

    private static java.io.InputStream stream(String s) {
        return new java.io.ByteArrayInputStream(s.getBytes(StandardCharsets.UTF_8));
    }
}
