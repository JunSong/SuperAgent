package com.superagent.runtime.cli;

import com.superagent.core.chat.AgentEvent;
import com.superagent.core.chat.AgentRunRequest;
import com.superagent.core.chat.Cancellation;
import com.superagent.core.chat.RunCredential;
import com.superagent.core.tenant.TenantContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Local probe against the real Kimi CLI, in the server's tenant shape. Run with -Dkimi.bin=/path/to/kimi. */
class KimiAcpProbeTest {

    @Test
    void keepsTheRealKimiWithTheRunnerConfig(@TempDir Path dir) throws Exception {
        String bin = System.getProperty("kimi.bin");
        assumeTrue(bin != null && Files.isExecutable(Path.of(bin)), "no -Dkimi.bin");
        Path cliHome = System.getProperty("cli.home") == null ? null : Path.of(System.getProperty("cli.home"));
        if (cliHome != null) {
            CliHomes.setRoot(cliHome);
        }
        KimiCliAgentRunner runner = new KimiCliAgentRunner(bin, 20);
        AcpKeptSessions pool = new AcpKeptSessions(new KimiCliAgentRunner.KimiProfile(runner), null,
                Duration.ofMinutes(1), 2);
        String mcp = "{\"mcpServers\":{\"superagent\":{\"type\":\"http\",\"url\":\"http://127.0.0.1:18080/mcp\","
                + "\"headers\":{\"Authorization\":\"Bearer probe-token\"}}}}";
        AgentRunRequest req = new AgentRunRequest("probe", null, dir.toString(), "hi", "kimi-k3",
                List.of("Read", "Bash"), false, mcp, "You are terse.")
                .withCredential(new RunCredential("c1", "https://api.moonshot.cn/v1", "sk-fake", false));
        List<AgentEvent> events = new ArrayList<>();
        boolean took = TenantContext.call("superagent", () -> pool.run(req, events::add, new Cancellation()));
        System.out.println("PROBE took=" + took + " events=" + events);
        pool.closeAll();
    }
}
