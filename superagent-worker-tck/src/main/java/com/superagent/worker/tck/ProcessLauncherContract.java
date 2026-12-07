package com.superagent.worker.tck;

import com.superagent.core.process.Collect;
import com.superagent.core.process.LaunchSpec;
import com.superagent.core.process.LaunchedProcess;
import com.superagent.core.process.Placeholders;
import com.superagent.core.process.ProcessLauncher;
import com.superagent.core.process.StagedFile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * What every {@link ProcessLauncher} must do, whatever machine the process runs on. An implementation's test extends
 * this and says how to reach that machine; failing any of these means it can't stand in for another.
 */
@DisabledOnOs(OS.WINDOWS)
public abstract class ProcessLauncherContract {

    protected abstract ProcessLauncher launcher();

    /** A new, empty directory on the machine processes run on. */
    protected abstract Path newDirectory() throws IOException;

    /** The content of {@code name} in {@code dir} there. */
    protected abstract String read(Path dir, String name) throws IOException;

    private LaunchSpec sh(String script, Path dir) {
        return LaunchSpec.of(List.of("sh", "-c", script), dir).tracked(false);
    }

    private static String out(LaunchedProcess p) throws IOException, InterruptedException {
        String out = new String(p.stdout().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(p.waitFor(Duration.ofSeconds(20))).as("ended").isTrue();
        return out;
    }

    @Test
    void itRunsInItsDirectoryWithWhatItAddsAndReportsHowItEnded() throws Exception {
        Path dir = newDirectory();
        LaunchedProcess p = launcher().launch(sh("pwd; echo \"$RUN_VALUE\"; exit 3", dir).env(Map.of("RUN_VALUE", "v1")));
        List<String> lines = out(p).lines().toList();
        assertThat(Path.of(lines.get(0)).toRealPath()).isEqualTo(dir.toRealPath());
        assertThat(lines.get(1)).isEqualTo("v1");
        assertThat(p.exitCode()).isEqualTo(3);
        assertThat(p.alive()).isFalse();
    }

    /**
     * What its spec asks to collect comes back once it has ended: from the files it changed under the directory the
     * variable names, the matching lines, the last {@code tail} of each; a file it didn't change isn't read.
     */
    @Test
    void whatItAsksToCollectComesBackWhenItEnds() throws Exception {
        Path state = newDirectory();
        String script = "mkdir -p \"$STATE/sessions/2026\" && cd \"$STATE/sessions/2026\""
                + " && printf '\"type\":\"token_count\" 1\\nother\\n\"type\":\"token_count\" 2\\n' > rollout-a-t1.jsonl"
                + " && printf '\"type\":\"token_count\" old\\n' > rollout-a-t0.jsonl && touch -t 200001010000 rollout-a-t0.jsonl";
        LaunchedProcess p = launcher().launch(sh(script, newDirectory()).env(Map.of("STATE", state.toString()))
                .collect(new Collect("STATE", ".not-used", "sessions/**/rollout-*.jsonl", "\"type\":\"token_count\"", 1)));
        out(p);
        assertThat(p.exitCode()).isZero();
        assertThat(p.collected()).containsExactly(new Collect.Collected("sessions/2026/rollout-a-t1.jsonl",
                List.of("\"type\":\"token_count\" 2")));
    }

    @Test
    void aNameItRemovesIsGone() throws Exception {
        LaunchedProcess p = launcher().launch(sh("echo \"${GONE:-none}\"", newDirectory())
                .env(Map.of("GONE", "here")).unsetEnv(List.of("GONE")));
        assertThat(out(p).strip()).isEqualTo("none");
    }

    @Test
    void whatIsWrittenToItsInputReachesIt() throws Exception {
        LaunchedProcess p = launcher().launch(sh("cat", newDirectory()));
        p.stdin().write("hello\n".getBytes(StandardCharsets.UTF_8));
        p.stdin().close();
        assertThat(out(p)).isEqualTo("hello\n");
    }

    @Test
    void itsOutputsArePipedMergedDiscardedOrWrittenToAFile() throws Exception {
        Path dir = newDirectory();
        String both = "echo out; echo err >&2";
        LaunchedProcess piped = launcher().launch(sh(both, dir));
        assertThat(new String(piped.stderr().readAllBytes(), StandardCharsets.UTF_8)).isEqualTo("err\n");
        assertThat(out(piped)).isEqualTo("out\n");
        assertThat(out(launcher().launch(sh(both, dir).stderr(LaunchSpec.Output.MERGE)))).contains("out", "err");
        assertThat(out(launcher().launch(sh(both, dir).stdout(LaunchSpec.Output.DISCARD).stderr(LaunchSpec.Output.DISCARD))))
                .isEmpty();

        LaunchedProcess toFile = launcher().launch(sh(both, dir).stdoutFile("run.log").stderr(LaunchSpec.Output.MERGE));
        assertThat(toFile.waitFor(Duration.ofSeconds(20))).isTrue();
        assertThat(read(dir, "run.log")).contains("out", "err");
    }

    @Test
    void killEndsItTogetherWithWhatItStarted() throws Exception {
        Path dir = newDirectory();
        LaunchedProcess p = launcher().launch(sh("sleep 60 & echo $!; wait", dir));
        long child = Long.parseLong(new java.io.BufferedReader(new java.io.InputStreamReader(p.stdout(), StandardCharsets.UTF_8))
                .readLine().strip());
        assertThat(p.waitFor(Duration.ofMillis(300))).as("still running").isFalse();
        p.kill();
        assertThat(p.waitFor(Duration.ofSeconds(20))).isTrue();
        assertThat(p.alive()).isFalse();
        assertThat(gone(child)).as("its child is gone too").isTrue();
    }

    @Test
    void terminateLetsItEndThenMakesSureItHas() throws Exception {
        LaunchedProcess p = launcher().launch(sh("trap '' TERM; sleep 60", newDirectory()));
        Thread.sleep(200);
        p.terminate(Duration.ofMillis(500)); // it ignores the polite way: forced after the grace
        assertThat(p.waitFor(Duration.ofSeconds(20))).isTrue();
        assertThat(p.alive()).isFalse();
    }

    @Test
    void stagedFilesAreThereForTheRunOnlyAndPrivate() throws Exception {
        Path dir = newDirectory();
        LaunchSpec spec = LaunchSpec.of(List.of("sh", "-c", "cat \"$CONF\"; printf '|'; cat \"$0\"; printf '|%s|' \"$CONF\"; "
                        + "ls -l \"$CONF\" | cut -c1-10", Placeholders.run("args.txt")), dir).tracked(false)
                .env(Map.of("CONF", Placeholders.run("conf/a.json")))
                .stage(StagedFile.text(Placeholders.run("conf/a.json"), "A"))
                .stage(StagedFile.text(Placeholders.run("args.txt"), "B"));
        LaunchedProcess p = launcher().launch(spec);
        String[] out = out(p).strip().split("\\|");
        assertThat(out[0]).isEqualTo("A");
        assertThat(out[1]).isEqualTo("B");
        assertThat(out[3]).as("only the server's user reads it: it may hold a key").isEqualTo("-rw-------");
        String staged = out[2];
        assertThat(staged).doesNotContain("${");
        p.waitFor();
        // Once waited for, gone: a run started next with the same staged paths must not lose its files to this one's cleanup.
        assertThat(exists(staged)).as("removed by the time waiting for the run returns").isFalse();
    }

    @Test
    void onlyThePlatformsOwnPlaceholdersAreTouchedAndAFileStaysWhereItsPlaceholderSays() throws Exception {
        // A command's own ${...} (a shell variable) is the command's: it reaches it as written.
        LaunchedProcess p = launcher().launch(LaunchSpec.of(List.of("sh", "-c", "echo \"${MARK:-unset}\"", "${HOME}"), newDirectory())
                .tracked(false));
        assertThat(out(p).strip()).isEqualTo("unset");
        assertThatThrownBy(() -> launcher().launch(LaunchSpec.of(List.of("true"), newDirectory())
                .stage(StagedFile.text(Placeholders.run("../../escape"), "x"))))
                .isInstanceOf(IllegalArgumentException.class);
    }

    /** Whether a path exists on the machine processes run on; an implementation on another machine overrides it. */
    protected boolean exists(String path) {
        return java.nio.file.Files.exists(Path.of(path));
    }

    @Test
    void aProgramThatIsNotThereStartsNothing() {
        assertThatThrownBy(() -> launcher().launch(LaunchSpec.of(List.of("no-such-program-" + System.nanoTime()), newDirectory())))
                .isInstanceOf(IOException.class);
    }

    /** Whether a process of this id is no longer running there; an implementation on another machine overrides it. */
    protected boolean gone(long pid) throws InterruptedException {
        for (int i = 0; i < 50; i++) {
            if (ProcessHandle.of(pid).map(h -> !h.isAlive()).orElse(true)) {
                return true;
            }
            Thread.sleep(100);
        }
        return false;
    }
}
