package com.superagent.plugin.coding;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** A remote repository's task pushes its branch as it goes, and another machine carries on from it (v0.4 §8). */
class RemoteBranchTest {

    @TempDir
    Path tmp;

    private final Git git = new Git(Map.of("PATH", System.getenv("PATH")));

    private String run(Path dir, String... args) {
        Git.Result r = git.git(dir, args);
        assertThat(r.ok()).as("git %s: %s", String.join(" ", args), r.output()).isTrue();
        return r.out().strip();
    }

    private void origin() throws Exception {
        Path seed = Files.createDirectories(tmp.resolve("seed"));
        run(seed, "init", "-q");
        run(seed, "symbolic-ref", "HEAD", "refs/heads/main");
        Files.writeString(seed.resolve("README.md"), "app\n");
        run(seed, "add", "-A");
        run(seed, "-c", "user.name=t", "-c", "user.email=t@t", "commit", "-qm", "init");
        run(tmp, "clone", "-q", "--bare", seed.toString(), tmp.resolve("origin.git").toString());
    }

    private CodingState remote(String repo) {
        CodingState s = new CodingState();
        s.mode = "remote";
        s.repo = repo;
        return s;
    }

    @Test
    void aCloneThatFailedHalfwayIsClonedAgainNotReused() throws Exception {
        origin();
        Path root = Files.createDirectories(tmp.resolve("machine"));
        // What a checkout cut short ("Filename too long") leaves: the repository, files missing, others in the way.
        Path left = root.resolve("code").resolve("t2");
        run(Files.createDirectories(root.resolve("code")), "clone", "-q", tmp.resolve("origin.git").toString(), left.toString());
        Files.delete(left.resolve("README.md"));
        Files.writeString(left.resolve("stray.txt"), "half\n");

        Workspace ws = new Workspace(git);
        CodingState s = remote(tmp.resolve("origin.git").toUri().toString());
        Path dir = ws.provision(s, root, "t2", Map.of());

        assertThat(dir.resolve("README.md")).hasContent("app");
        assertThat(dir.resolve("stray.txt")).doesNotExist();
        assertThat(run(dir, "rev-parse", "--abbrev-ref", "HEAD")).isEqualTo(s.branch);
        Files.writeString(dir.resolve("work.txt"), "mine\n");
        ws.provision(s, root, "t2", Map.of()); // its own finished clone: kept, work and all
        assertThat(dir.resolve("work.txt")).hasContent("mine");
    }

    @Test
    void aFailedCloneLeavesNothingForTheRetryToTripOver() throws Exception {
        Path root = Files.createDirectories(tmp.resolve("machine"));
        CodingState s = remote(tmp.resolve("missing.git").toUri().toString());
        assertThatThrownBy(() -> new Workspace(git).provision(s, root, "t3", Map.of()))
                .hasMessageContaining("git clone");
        assertThat(root.resolve("code").resolve("t3")).doesNotExist();
        assertThat(s.cloned).isNull();
    }

    @Test
    void thePushedBranchOutlivesTheMachineItWasWrittenOn() throws Exception {
        origin();

        Workspace ws = new Workspace(git);
        CodingState s = new CodingState();
        s.mode = "remote";
        s.repo = tmp.resolve("origin.git").toUri().toString(); // file://, standing in for https
        Path first = ws.provision(s, Files.createDirectories(tmp.resolve("machine-a")), "t1", Map.of());
        String base = s.baseSha;
        Files.writeString(first.resolve("a.txt"), "one\n");
        ws.commitAll(s, "a");
        assertThat(ws.push(s, Map.of())).isNull();
        assertThat(s.pushed).isTrue();

        // History rewritten since (the change squashed, as before a rebase): the task's own branch is replaced.
        Files.writeString(first.resolve("b.txt"), "two\n");
        ws.commitAll(s, "b");
        run(first, "reset", "-q", "--soft", base);
        run(first, "-c", "user.name=t", "-c", "user.email=t@t", "commit", "-qm", "a and b");
        assertThat(ws.push(s, Map.of())).isNull();

        // That machine is gone: another clones and carries on from the branch, on the base it started from.
        Path second = ws.provision(s, Files.createDirectories(tmp.resolve("machine-b")), "t1", Map.of());
        assertThat(second).isNotEqualTo(first);
        assertThat(second.resolve("a.txt")).hasContent("one");
        assertThat(second.resolve("b.txt")).hasContent("two");
        assertThat(s.baseSha).isEqualTo(base);
        assertThat(run(second, "rev-parse", "--abbrev-ref", "HEAD")).isEqualTo(s.branch);
        assertThat(ws.diff(s, 10_000)).contains("one").contains("two");

        Files.writeString(second.resolve("c.txt"), "three\n");
        ws.commitAll(s, "c");
        assertThat(ws.push(s, Map.of())).isNull();
        assertThat(run(tmp.resolve("origin.git"), "log", "--format=%s", s.branch)).startsWith("c");
    }
}
