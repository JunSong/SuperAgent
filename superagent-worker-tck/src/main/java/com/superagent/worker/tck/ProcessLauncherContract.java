package com.superagent.worker.tck;

import com.superagent.core.process.LaunchSpec;
import com.superagent.core.process.LaunchedProcess;
import com.superagent.core.process.ProcessLauncher;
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
