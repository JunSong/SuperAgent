package com.superagent.runtime.cli;

import com.superagent.core.chat.AgentRunRequest;
import com.superagent.core.chat.RunCredential;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * When a CLI is on the gateway managed-eligible list ({@code deepseek} / {@code claude} / {@code kimi}),
 * the process only sees a gateway run token — never the company key.
 * One representative case per eligible runner (env / argv / run config as applicable).
 * {@link #grokLegacyCredentialKeepsRealKeyAndClearsStaleHostLeftovers} covers the non-managed legacy path.
 */
class ManagedCliNoRealKeyTest {

    private static final String COMPANY_KEY = "sk-company-secret-never-in-cli";
    private static final String HOST_OPENAI_KEY = "sk-host-openai-inherited";
    private static final String RUN_TOKEN = "run-token-abc123";
    private static final String GATEWAY = "http://gateway.example:18080/api/v1/gateway/model/anthropic";
    private static final String GATEWAY_OPENAI = "http://gateway.example:18080/api/v1/gateway/model/openai";

    @Test
    void claudeManagedCredentialUsesTokenNotCompanyKey() throws Exception {
        RunCredential managed = new RunCredential("run-1", GATEWAY, RUN_TOKEN, true);
        ProcessBuilder pb = new ProcessBuilder("claude");
        pb.environment().put("ANTHROPIC_API_KEY", COMPANY_KEY);
        ClaudeCliAgentRunner.applyCredential(pb.environment(), managed);
        Map<String, String> env = pb.environment();
        assertThat(env).containsEntry("ANTHROPIC_AUTH_TOKEN", RUN_TOKEN)
                .containsEntry("ANTHROPIC_BASE_URL", GATEWAY)
                .doesNotContainKey("ANTHROPIC_API_KEY");
        assertThat(env.values()).noneMatch(v -> v != null && v.contains(COMPANY_KEY));
        assertThat(pb.command()).noneMatch(a -> a.contains(COMPANY_KEY) || a.contains(RUN_TOKEN));

        AgentRunRequest req = request(managed);
        Path settings = ClaudeCliAgentRunner.writeRunSettings(req);
        assertThat(settings).isNotNull();
        String text = Files.readString(settings);
        assertThat(text).contains(RUN_TOKEN).doesNotContain(COMPANY_KEY);
        List<String> cmd = new ClaudeCliAgentRunner("claude", 600).buildCommand(req, null, settings);
        assertThat(String.join(" ", cmd)).doesNotContain(COMPANY_KEY).doesNotContain(RUN_TOKEN);
    }

    @Test
    void deepseekAnthropicManagedEnvArgvAndPatchExcludeCompanyKey() throws Exception {
        // Catalog protocol for deepseek is Anthropic Messages (api.deepseek.com/anthropic).
        RunCredential managed = new RunCredential("run-1", GATEWAY, RUN_TOKEN, true);
        DeepSeekCliAgentRunner runner = new DeepSeekCliAgentRunner("dsh", 60);
        AgentRunRequest req = new AgentRunRequest("s1", "s1", "/tmp", "hi", "deepseek-chat",
                List.of(), false, null, null).withCredential(managed);

        Map<String, String> env = runner.environment(req);
        assertThat(env).containsEntry("DEEPSEEK_API_KEY", RUN_TOKEN)
                .containsEntry("DEEPSEEK_BASE_URL", GATEWAY);
        assertThat(env.values()).noneMatch(v -> v != null && v.contains(COMPANY_KEY));

        List<Path> cleanup = new ArrayList<>();
        try {
            List<String> cmd = runner.buildCommand(req, null, cleanup);
            assertThat(String.join(" ", cmd)).doesNotContain(COMPANY_KEY).doesNotContain(RUN_TOKEN);
            String patch = DeepSeekCliAgentRunner.patch(req);
            assertThat(patch).isNotBlank().doesNotContain(COMPANY_KEY).doesNotContain(RUN_TOKEN);
            assertThat(patch).contains("deepseek-chat");
            for (Path file : cleanup) {
                assertThat(Files.readString(file)).doesNotContain(COMPANY_KEY).doesNotContain(RUN_TOKEN);
            }
        } finally {
            for (Path file : cleanup) {
                Files.deleteIfExists(file);
            }
        }
    }

    @Test
    void kimiManagedConfigUsesTokenNotCompanyKey() throws Exception {
        RunCredential managed = new RunCredential("run-1", GATEWAY_OPENAI, RUN_TOKEN, true);
        String cfg = KimiCliAgentRunner.config("kimi-k2", managed.baseUrl(), managed.apiKey());
        assertThat(cfg).contains(RUN_TOKEN).contains(managed.baseUrl()).doesNotContain(COMPANY_KEY);
    }

    @Test
    void grokLegacyCredentialKeepsRealKeyAndClearsStaleHostLeftovers() {
        RunCredential legacy = new RunCredential("k-real", "https://api.x.ai/v1", COMPANY_KEY, false);
        Map<String, String> env = new HashMap<>();
        env.put("XAI_API_KEY", "sk-stale-other");
        env.put("OPENAI_API_KEY", HOST_OPENAI_KEY);
        env.put("GROK_MODELS_BASE_URL", "https://stale.example/compatibility");
        GrokAcpAgentRunner.applyCredential(env, legacy);
        assertThat(env).containsEntry("XAI_API_KEY", COMPANY_KEY)
                .containsEntry("GROK_XAI_API_BASE_URL", "https://api.x.ai/v1")
                .doesNotContainKey("OPENAI_API_KEY")
                .doesNotContainKey("GROK_MODELS_BASE_URL");
        assertThat(env.values()).noneMatch(v -> v != null && v.contains(HOST_OPENAI_KEY));
        assertThat(env.values()).noneMatch(v -> v != null && v.contains("sk-stale-other"));
    }

    private static AgentRunRequest request(RunCredential credential) {
        return new AgentRunRequest("s1", "s1", "/tmp", "hi", null, List.of(), false, null, null)
                .withCredential(credential);
    }
}
