package com.superagent.runtime.cli;

import com.superagent.core.chat.AgentRunRequest;
import com.superagent.core.tenant.Company;
import com.superagent.core.tenant.TenantContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** The CLIs' own state (keys in config files, transcripts, logins) lives per company, outside every workspace. */
@Isolated // sets the process-wide root
class CliHomesTest {

    @Test
    void stateLeavesTheWorkspaceAndEachCompanyGetsItsOwnConfig(@TempDir Path tmp) throws Exception {
        Path root = tmp.resolve("cli-home");
        Path workspace = Files.createDirectories(tmp.resolve("ws"));
        CliHomes.setRoot(root);
        AgentRunRequest run = new AgentRunRequest("s1", null, workspace.toString(), "hi", "m", List.of(), false,
                null, null, List.of(), null, null);
        // A conversation from before: its Kimi home sat under the workspace.
        Path old = Files.createDirectories(workspace.resolve(".superagent/kimi-home/s1"));
        Files.writeString(old.resolve("wire.jsonl"), "{}");

        Path home = TenantContext.call("acme", () -> CliHomes.session(run, "kimi-home"));
        assertThat(home).isEqualTo(root.resolve("acme/kimi-home/s1").toAbsolutePath().normalize());
        assertThat(home.startsWith(workspace)).isFalse();
        assertThat(home.resolve("wire.jsonl")).exists(); // moved, so the conversation resumes
        assertThat(old).doesNotExist();

        // Claude Code / Codex: the built-in company is the operator's (machine config); any other gets its own dir.
        assertThat(TenantContext.call(Company.DEFAULT_ID, () -> CliHomes.companyConfig("codex"))).isNull();
        Path acme = TenantContext.call("acme", () -> CliHomes.companyConfig("codex"));
        Path beta = TenantContext.call("beta", () -> CliHomes.companyConfig("codex"));
        assertThat(acme).isDirectory().isNotEqualTo(beta);
        assertThat(acme.startsWith(root.toAbsolutePath().normalize().resolve("acme"))).isTrue();
    }
}
