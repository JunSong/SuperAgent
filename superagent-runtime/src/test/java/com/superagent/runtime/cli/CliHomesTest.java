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

    /** v0.4 §3, §6: an employee's conversations keep their CLI state under them, and it goes when they leave. */
    @Test
    void anEmployeesSessionCacheIsKeptUnderThemAndDroppedWithThem(@TempDir Path tmp) throws Exception {
        Path root = tmp.resolve("cli-home");
        CliHomes.setRoot(root);
        Path theirs = tmp.resolve("workspaces/acme/u-1/chats/s7");
        Path companyLevel = Files.createDirectories(root.resolve("acme/kimi-home/s7")); // kept there before
        Files.writeString(companyLevel.resolve("wire.jsonl"), "{}");

        Path home = TenantContext.call("acme", () -> CliHomes.session(theirs, "s7", "kimi-home"));
        assertThat(home).isEqualTo(root.resolve("acme/people/u-1/kimi-home/s7").toAbsolutePath().normalize());
        assertThat(home.resolve("wire.jsonl")).as("moved: the conversation resumes").exists();
        assertThat(TenantContext.call("acme", () -> CliHomes.sessionDir("kimi-home", "s7"))).isEqualTo(home);
        assertThat(CliHomes.employeeOf(tmp.resolve("workspaces/acme/chats/s0"), "acme")).as("no one's").isNull();
        Path other = TenantContext.call("acme", () -> CliHomes.session(tmp.resolve("workspaces/acme/u-2/tasks/t1"), "t1", "grok-home"));

        CliHomes.dropEmployee("acme", "u-1");
        assertThat(home).doesNotExist();
        assertThat(other).as("another employee's").exists();
    }

    @Test
    void onlyTheBuiltInCompanyRunsAsTheOperatorUnlessTheServerIsOnePersonsAlone() {
        assertThat(CliHomes.runsAsOperator(Company.DEFAULT_ID, false)).isTrue();
        assertThat(CliHomes.runsAsOperator("acme", false)).isFalse();
        assertThat(CliHomes.runsAsOperator("acme", true)).isTrue();
        assertThat(CliHomes.runsAsOperator(null, true)).isFalse(); // no company, no logins
    }
}
