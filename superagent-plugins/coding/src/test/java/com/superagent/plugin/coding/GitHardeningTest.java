package com.superagent.plugin.coding;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** What an agent writes into a repository's config doesn't get to run programs through git. */
class GitHardeningTest {

    @TempDir
    Path dir;

    @Test
    void hooksAndFsmonitorTheAgentConfiguredDoNotRun() throws Exception {
        Git git = new Git(Map.of("PATH", System.getenv("PATH")));
        assertThat(git.git(dir, "init", "-q").ok()).isTrue();
        Path marker = dir.resolve("ran");
        // A hook and an fsmonitor command, as an agent could set them in the working copy.
        Path hooks = Files.createDirectories(dir.resolve(".git/hooks"));
        Path hook = hooks.resolve("pre-commit");
        Files.writeString(hook, "#!/bin/sh\ntouch '" + marker + "'\n");
        hook.toFile().setExecutable(true);
        Path monitor = dir.resolve("monitor.sh");
        Files.writeString(monitor, "#!/bin/sh\ntouch '" + marker + "'\n");
        monitor.toFile().setExecutable(true);
        assertThat(git.git(dir, "config", "core.fsmonitor", monitor.toString()).ok()).isTrue();
        Files.writeString(dir.resolve("a.txt"), "x");

        git.git(dir, "add", "a.txt");
        Git.Result commit = git.git(dir, "-c", "user.name=t", "-c", "user.email=t@t", "commit", "-q", "-m", "first");
        git.git(dir, "status");

        assertThat(commit.ok()).as(commit.output()).isTrue();
        assertThat(marker).doesNotExist();
        assertThat(Git.HARDENING).contains("core.hooksPath=" + (System.getProperty("os.name").toLowerCase().contains("win")
                ? "NUL" : "/dev/null"), "protocol.ext.allow=never", "credential.helper=");
        assertThat(Git.isWorktree(dir)).isFalse();

        // An external diff program the agent set: not run, and the diff still comes out.
        assertThat(git.git(dir, "config", "diff.external", monitor.toString()).ok()).isTrue();
        Files.writeString(dir.resolve("a.txt"), "y");
        Git.Result diff = git.git(dir, "diff");
        assertThat(diff.ok()).as(diff.output()).isTrue();
        assertThat(diff.out()).contains("+y");
        assertThat(marker).doesNotExist();
        assertThat(Git.noExternalDiff("-c", "x=y", "diff", "--stat")).containsExactly("-c", "x=y", "diff", "--no-ext-diff",
                "--no-textconv", "--stat");
        assertThat(Git.noExternalDiff("commit", "-m", "diff")).containsExactly("commit", "-m", "diff");
    }
}
