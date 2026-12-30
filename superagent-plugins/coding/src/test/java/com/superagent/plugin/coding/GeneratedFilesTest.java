package com.superagent.plugin.coding;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/** What the verify commands leave behind (build output, caches) stays out of the task's commits. */
@DisabledOnOs(OS.WINDOWS)
class GeneratedFilesTest {

    @TempDir
    Path repo;

    private String sh(String... cmd) throws Exception {
        Process p = new ProcessBuilder(cmd).directory(repo.toFile()).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes());
        assertThat(p.waitFor()).as(String.join(" ", cmd) + ": " + out).isZero();
        return out;
    }

    @Test
    void whatTheChecksProducedIsLeftInTheWorktreeButNeverCommitted() throws Exception {
        sh("git", "init", "-q");
        sh("git", "symbolic-ref", "HEAD", "refs/heads/main");
        Files.writeString(repo.resolve("calc.py"), "def add(a, b):\n    return a + b\n");
        sh("git", "add", "-A");
        sh("git", "-c", "user.name=t", "-c", "user.email=t@t", "commit", "-qm", "init");
        CodingState s = new CodingState();
        s.dir = repo.toString();
        s.baseSha = sh("git", "rev-parse", "HEAD").strip();
        Workspace ws = new Workspace(new Git(Map.of()));

        Files.createDirectories(repo.resolve("pkg"));
        Files.writeString(repo.resolve("pkg/mod.py"), "x = 1\n"); // the task's own, not committed yet
        Set<String> before = ws.untracked(s);

        // What running the tests leaves behind.
        Files.createDirectories(repo.resolve("__pycache__"));
        Files.writeString(repo.resolve("__pycache__/calc.cpython-312.pyc"), "pyc");
        Files.createDirectories(repo.resolve("pkg/__pycache__"));
        Files.writeString(repo.resolve("pkg/__pycache__/mod.cpython-312.pyc"), "pyc");
        Files.writeString(repo.resolve("test.log"), "ok");
        ws.noteGenerated(s, before);
        assertThat(s.generated).contains("__pycache__/", "test.log", "pkg/__pycache__/mod.cpython-312.pyc")
                .doesNotContain("pkg/", "pkg/mod.py");

        Files.writeString(repo.resolve("calc.py"), "def add(a, b):\n    return a + b\n\n\ndef mul(a, b):\n    return a * b\n");
        assertThat(ws.commitAll(s, "add mul")).isTrue();
        List<String> committed = sh("git", "show", "--name-only", "--format=", "HEAD").lines().filter(l -> !l.isBlank()).toList();
        assertThat(committed).containsExactlyInAnyOrder("calc.py", "pkg/mod.py");
        assertThat(repo.resolve("__pycache__/calc.cpython-312.pyc")).exists(); // still there for the next run
        assertThat(ws.untracked(s)).contains("test.log", "__pycache__/calc.cpython-312.pyc");
    }

    @Test
    void cachesTheAgentMadeOrCommittedItselfLeaveTheBranch() throws Exception {
        sh("git", "init", "-q");
        sh("git", "symbolic-ref", "HEAD", "refs/heads/main");
        Files.writeString(repo.resolve("calc.py"), "def add(a, b):\n    return a + b\n");
        Files.createDirectories(repo.resolve("vendor/node_modules/x"));
        Files.writeString(repo.resolve("vendor/node_modules/x/index.js"), "kept"); // the user's own: tracked, not touched
        sh("git", "add", "-A");
        sh("git", "-c", "user.name=t", "-c", "user.email=t@t", "commit", "-qm", "init");
        CodingState s = new CodingState();
        s.dir = repo.toString();
        s.baseSha = sh("git", "rev-parse", "HEAD").strip();
        Workspace ws = new Workspace(new Git(Map.of()));

        // The agent ran the tests itself (no verify step saw it) and committed everything, caches included.
        Files.writeString(repo.resolve("calc.py"), "def add(a, b):\n    return a + b\n\n\ndef sub(a, b):\n    return a - b\n");
        Files.createDirectories(repo.resolve("__pycache__"));
        Files.writeString(repo.resolve("__pycache__/calc.cpython-312.pyc"), "pyc");
        sh("git", "add", "-A");
        sh("git", "-c", "user.name=a", "-c", "user.email=a@a", "commit", "-qm", "agent");
        Files.createDirectories(repo.resolve(".pytest_cache/v"));
        Files.writeString(repo.resolve(".pytest_cache/v/lastfailed"), "{}");
        Files.writeString(repo.resolve("vendor/node_modules/x/index.js"), "changed");

        assertThat(ws.commitAll(s, "leftovers")).isTrue();
        List<String> tree = sh("git", "ls-tree", "-r", "--name-only", "HEAD").lines().toList();
        assertThat(tree).containsExactlyInAnyOrder("calc.py", "vendor/node_modules/x/index.js");
        assertThat(sh("git", "show", "HEAD:vendor/node_modules/x/index.js")).isEqualTo("changed");
        assertThat(repo.resolve("__pycache__/calc.cpython-312.pyc")).exists();
    }
}
