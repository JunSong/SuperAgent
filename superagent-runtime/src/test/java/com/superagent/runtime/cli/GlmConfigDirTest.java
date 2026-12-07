package com.superagent.runtime.cli;

import com.superagent.core.chat.AgentRunRequest;
import com.superagent.core.process.Placeholders;
import com.superagent.core.tenant.Company;
import com.superagent.core.tenant.TenantContext;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** GLM's config directory is named, never made, here: the machine that runs it fills it in, and it's never ~/.claude. */
class GlmConfigDirTest {

    private static String configDir(String company) throws Exception {
        GlmCliAgentRunner runner = new GlmCliAgentRunner("claude", 30);
        Map<String, String> env = new HashMap<>();
        TenantContext.callChecked(company, () -> {
            runner.applyEnvironment(env, new AgentRunRequest("s", null, "/tmp/ws", "hi", null, List.of(), false, null, null));
            return null;
        });
        return env.get("CLAUDE_CONFIG_DIR");
    }

    @Test
    void theOperatorsCompanyGetsADirectoryOfItsOwnAndAnotherCompanyItsOwnConfig() throws Exception {
        assertThat(configDir(Company.DEFAULT_ID)).isEqualTo(Placeholders.cliHome("glm"));
        assertThat(configDir("acme-" + java.util.UUID.randomUUID())).isEqualTo(Placeholders.cliConfig("glm"));
    }
}
