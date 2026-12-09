package com.superagent.runtime.process;

import com.superagent.core.process.LaunchSpec;
import com.superagent.core.process.LaunchedProcess;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** What a spec asks for is what the started process gets: its environment, its outputs, and its end. */
@DisabledOnOs(OS.WINDOWS)
class LocalProcessLauncherTest {

    private final LocalProcessLauncher launcher = new LocalProcessLauncher(null);

    @Test
    void leanCodexReadsTheExecutionMachinesConfigAndKeepsExplicitConnectors(@TempDir Path home) throws Exception {
        Files.writeString(home.resolve("config.toml"), "[mcp_servers.host_only]\ncommand='unused'\n"
                + "[mcp_servers.superagent]\nurl='http://old/mcp'\n");
        var process = launcher.build(LaunchSpec.of(List.of("codex", "exec", "-c",
                        "mcp_servers.superagent.url=\"http://scoped/mcp\"", "-c", "model_instructions_file=placeholder"), home)
                .env(Map.of("CODEX_HOME", home.toString(), "SUPERAGENT_CODEX_LEAN", "1",
                        "SUPERAGENT_CODEX_TEXT_INSTRUCTIONS", "C:\\Worker Temp\\text-instructions.txt")));
        assertThat(process.command()).contains("mcp_servers.host_only.enabled=false")
                .contains("model_instructions_file=\"C:\\\\Worker Temp\\\\text-instructions.txt\"")
                .doesNotContain("mcp_servers.superagent.enabled=false");
        assertThat(process.environment()).doesNotContainKeys("SUPERAGENT_CODEX_LEAN", "SUPERAGENT_CODEX_TEXT_INSTRUCTIONS");
        assertThat(process.environment()).containsEntry("CODEX_HOME", home.toString());
    }

    private static String run(LaunchSpec spec, LocalProcessLauncher launcher) throws Exception {
        LaunchedProcess p = launcher.launch(spec.tracked(false));
        String out = new String(p.stdout().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(p.waitFor(Duration.ofSeconds(10))).isTrue();
        return out;
    }

    @Test
    void aCliIsFoundOnTheSearchPathAndStartedByItsFullPath(@TempDir Path dir) throws Exception {
        Path bin = Files.createDirectories(dir.resolve("node/current/bin"));
        Path cli = Files.writeString(bin.resolve("fake-cli-" + java.util.UUID.randomUUID()), "#!/bin/sh\necho \"$0\"\n");
        assertThat(cli.toFile().setExecutable(true)).isTrue();
        LocalProcessLauncher withCli = new LocalProcessLauncher(new com.superagent.runtime.cli.CliPaths(dir.resolve("node").toString()));
        String out = run(LaunchSpec.of(List.of(cli.getFileName().toString()), dir).findCli(true), withCli);
        assertThat(out.strip()).isEqualTo(cli.toString());
    }

    @Test
    void theEnvironmentStartsFromTheAllowlist(@TempDir Path dir) throws Exception {
        ProcessBuilder plain = launcher.build(LaunchSpec.of(List.of("env"), dir));
        assertThat(plain.environment()).containsKey("PATH").doesNotContainKey("JAVA_TOOL_OPTIONS_NOT_SET");
        assertThat(plain.environment().keySet()).allMatch(k -> !k.contains("PASSWORD") && !k.startsWith("SUPERAGENT_"));

        String out = run(LaunchSpec.of(List.of("sh", "-c", "echo \"$RUN_KEY|$HOME\""), dir)
                .env(Map.of("RUN_KEY", "k1")), launcher);
        assertThat(out.strip()).startsWith("k1|");
    }

    @Test
    void namesCanBeKeptRemovedOrTheWholeEnvironmentInherited(@TempDir Path dir) {
        String inherited = System.getenv().keySet().stream().filter(k -> !k.equals("PATH") && !k.equals("HOME"))
                .findFirst().orElse(null);
        LaunchSpec spec = LaunchSpec.of(List.of("true"), dir);
        if (inherited != null) {
            assertThat(launcher.build(spec.keepEnv(List.of(inherited))).environment()).containsKey(inherited);
            assertThat(launcher.build(spec.inheritEnv(true)).environment()).containsKey(inherited);
        }
        assertThat(launcher.build(spec.inheritEnv(true).unsetEnv(List.of("PATH"))).environment()).doesNotContainKey("PATH");
        assertThat(launcher.build(spec.env(Map.of("X", "1")).unsetEnv(List.of("X"))).environment()).doesNotContainKey("X");
    }

    @Test
    void outputCanBeMergedDiscardedOrWrittenToAFile(@TempDir Path dir) throws Exception {
        List<String> both = List.of("sh", "-c", "echo out; echo err >&2");
        assertThat(run(LaunchSpec.of(both, dir).stderr(LaunchSpec.Output.MERGE), launcher)).contains("out", "err");
        assertThat(run(LaunchSpec.of(both, dir).stdout(LaunchSpec.Output.DISCARD), launcher)).isEmpty();

        LaunchedProcess p = launcher.launch(LaunchSpec.of(both, dir).stdoutFile("log.txt").tracked(false));
        assertThat(p.waitFor(Duration.ofSeconds(10))).isTrue();
        assertThat(Files.readString(dir.resolve("log.txt"))).contains("out");
        assertThat(p.exitCode()).isZero();
    }

    @Test
    void killEndsWhatItStartedToo(@TempDir Path dir) throws IOException, InterruptedException {
        Path pidFile = dir.resolve("child.pid");
        LaunchedProcess p = launcher.launch(LaunchSpec.of(List.of("sh", "-c", "sleep 30 & echo $! > child.pid; wait"), dir)
                .tracked(false));
        // The shell makes the file before it writes the pid into it: wait for the pid, not the file.
        for (int i = 0; i < 50 && (!Files.exists(pidFile) || Files.readString(pidFile).isBlank()); i++) {
            Thread.sleep(100);
        }
        long child = Long.parseLong(Files.readString(pidFile).strip());
        assertThat(ProcessHandle.of(child)).isPresent();
        p.kill();
        assertThat(p.waitFor(Duration.ofSeconds(10))).isTrue();
        for (int i = 0; i < 50 && ProcessHandle.of(child).map(ProcessHandle::isAlive).orElse(false); i++) {
            Thread.sleep(100);
        }
        assertThat(ProcessHandle.of(child).map(ProcessHandle::isAlive).orElse(false)).isFalse();
        assertThat(p.alive()).isFalse();
    }
}
