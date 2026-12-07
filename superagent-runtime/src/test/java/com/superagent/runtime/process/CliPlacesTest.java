package com.superagent.runtime.process;

import com.superagent.core.process.LaunchSpec;
import com.superagent.core.process.LaunchedProcess;
import com.superagent.core.process.Placeholders;
import com.superagent.core.process.StagedFile;
import com.superagent.core.tenant.Company;
import com.superagent.core.tenant.TenantContext;
import com.superagent.core.workspace.WorkspaceRef;
import com.superagent.runtime.cli.CliHomesAccess;
import com.superagent.runtime.workspace.LocalWorkspaceFiles;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** A CLI's state lives where the run's company keeps it on the machine that runs it, named by placeholder. */
@Isolated // sets the process-wide CLI home root
@DisabledOnOs(OS.WINDOWS)
class CliPlacesTest {

    private final LocalProcessLauncher launcher = new LocalProcessLauncher(null);

    private String run(LaunchSpec spec) throws Exception {
        LaunchedProcess p = launcher.launch(spec.tracked(false));
        String out = new String(p.stdout().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(p.waitFor(Duration.ofSeconds(10))).isTrue();
        return out;
    }

    @Test
    void theCompanysOwnConfigAndAConversationsStateAreItsOwnAndTheOperatorsCompanyUsesTheMachines(@TempDir Path tmp) throws Exception {
        Path root = tmp.resolve("cli-home");
        CliHomesAccess.setRoot(root);
        Path ws = Files.createDirectories(tmp.resolve("ws"));
        String session = Placeholders.cliSession("kimi-home", "s1");
        LaunchSpec spec = LaunchSpec.of(List.of("sh", "-c", "printf '%s|%s|' \"$CLAUDE_CONFIG_DIR\" \"$0\"; cat \"$0/config.toml\"", session), ws)
                .env(Map.of("CLAUDE_CONFIG_DIR", Placeholders.cliConfig("claude")))
                .stage(StagedFile.text(session + "/config.toml", "key = 1"));

        String acme = run(spec.company("acme")); // named on the spec: the caller needn't run in it
        String own = root.toAbsolutePath().resolve("acme").toString();
        assertThat(acme).isEqualTo(own + "/claude-config|" + own + "/kimi-home/s1|key = 1");
        Thread.sleep(300);
        assertThat(Path.of(own, "kimi-home/s1/config.toml")).as("staged: removed after the run").doesNotExist();
        assertThat(Path.of(own, "kimi-home/s1")).as("the conversation's state stays").isDirectory();

        String operator = TenantContext.call(Company.DEFAULT_ID, () -> {
            try {
                return run(spec);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
        assertThat(operator).as("no config of its own: the variable is left out").startsWith("|");
    }

    @Test
    void aRunWithNoWorkspaceWorksInItsOwnDirectoryWhichGoesWithIt(@TempDir Path tmp) throws Exception {
        Path root = tmp.resolve("cli-home");
        CliHomesAccess.setRoot(root);
        LaunchSpec spec = LaunchSpec.of(List.of("sh", "-c", "pwd; cat home/settings.json; echo \"|$HOME\""), Path.of(Placeholders.RUN))
                .env(Map.of("HOME", Placeholders.run("home")))
                .stage(StagedFile.text(Placeholders.run("home/settings.json"), "{}"));

        List<String> out = run(spec.company("acme")).lines().toList();
        Path dir = Path.of(out.get(0));
        assertThat(dir.toString()).startsWith(root.toAbsolutePath().resolve("acme/tmp") + "/run-");
        assertThat(out.get(1)).isEqualTo("{}|" + dir.resolve("home"));
        Thread.sleep(300);
        assertThat(dir).as("removed after the run").doesNotExist();
    }

    @Test
    void aCompanysCliConfigIsReadNeverWritten(@TempDir Path tmp) throws Exception {
        Path root = tmp.resolve("cli-home");
        CliHomesAccess.setRoot(root);
        Path rollouts = Files.createDirectories(root.resolve("acme/codex-config/sessions"));
        Files.writeString(rollouts.resolve("rollout-1.jsonl"), "{}\n");
        LocalWorkspaceFiles files = new LocalWorkspaceFiles();
        WorkspaceRef codex = WorkspaceRef.cliConfig(WorkspaceRef.LOCAL, "acme", "codex");

        assertThat(files.list(codex, "sessions")).containsExactly("rollout-1.jsonl");
        assertThat(new String(files.read(codex, "sessions/rollout-1.jsonl"), StandardCharsets.UTF_8)).isEqualTo("{}\n");
        assertThatThrownBy(() -> files.write(codex, "sessions/x", "y".getBytes(StandardCharsets.UTF_8)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> files.delete(codex, "sessions")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> files.read(codex, "../../other/codex-config/x")).isInstanceOf(IllegalArgumentException.class);
        assertThat(rollouts.resolve("rollout-1.jsonl")).exists();

        Files.createDirectories(root.resolve("acme/kimi-home/s1/logs")).resolve("wire.jsonl").toFile().createNewFile();
        WorkspaceRef kimi = WorkspaceRef.cliSession(WorkspaceRef.LOCAL, "acme", "kimi-home", "s1");
        assertThat(files.list(kimi, "logs")).containsExactly("wire.jsonl");
        assertThatThrownBy(() -> files.mkdirs(kimi, "x")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> WorkspaceRef.cliSession(WorkspaceRef.LOCAL, "acme", "kimi-home", "../s2"))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
