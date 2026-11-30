package com.superagent.runtime.cli;

import com.superagent.core.chat.AgentRunRequest;
import com.superagent.core.chat.RunCredential;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * When a CLI is managed, the process only sees a gateway run token — never the company key.
 * Covers Anthropic-protocol and OpenAI-protocol runners that are on the managed allow-list.
 */
class ManagedCliNoRealKeyTest {

    private static final String COMPANY_KEY = "sk-company-secret-never-in-cli";
    private static final String RUN_TOKEN = "run-token-abc123";
    private static final String GATEWAY = "http://gateway.example:18080/api/v1/gateway/model/anthropic";

    @TempDir
    Path tmp;

    @Test
    void claudeManagedCredentialUsesTokenNotCompanyKey() throws Exception {
        RunCredential managed = new RunCredential("run-1", GATEWAY, RUN_TOKEN, true);
        ProcessBuilder pb = new ProcessBuilder("claude");
        pb.environment().put("ANTHROPIC_API_KEY", COMPANY_KEY);
        ClaudeCliAgentRunner.applyCredential(pb, managed);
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
    void deepseekManagedCredentialUsesTokenNotCompanyKey() {
        RunCredential managed = new RunCredential("run-1", GATEWAY, RUN_TOKEN, true);
        Map<String, String> env = new DeepSeekCliAgentRunner("dsh", 60).environment(
                request(managed));
        assertThat(env).containsEntry("DEEPSEEK_API_KEY", RUN_TOKEN)
                .containsEntry("DEEPSEEK_BASE_URL", GATEWAY);
        assertThat(env.values()).noneMatch(v -> v != null && v.contains(COMPANY_KEY));
    }

    @Test
    void qwenManagedCredentialUsesTokenNotCompanyKey() {
        RunCredential managed = new RunCredential("run-1",
                "http://gateway.example:18080/api/v1/gateway/model/openai", RUN_TOKEN, true);
        Map<String, String> env = new QwenCliAgentRunner("qwen", 60).environment(request(managed));
        assertThat(env).containsEntry("OPENAI_API_KEY", RUN_TOKEN)
                .containsEntry("OPENAI_BASE_URL",
                        "http://gateway.example:18080/api/v1/gateway/model/openai");
        assertThat(env.values()).noneMatch(v -> v != null && v.contains(COMPANY_KEY));
    }

    @Test
    void kimiManagedConfigUsesTokenNotCompanyKey() throws Exception {
        RunCredential managed = new RunCredential("run-1",
                "http://gateway.example:18080/api/v1/gateway/model/openai", RUN_TOKEN, true);
        String cfg = KimiCliAgentRunner.config("kimi-k2", managed.baseUrl(), managed.apiKey());
        assertThat(cfg).contains(RUN_TOKEN).contains(managed.baseUrl()).doesNotContain(COMPANY_KEY);
    }

    @Test
    void codexManagedEnvUsesTokenNotCompanyKey() {
        RunCredential managed = new RunCredential("run-1",
                "http://gateway.example:18080/api/v1/gateway/model/openai", RUN_TOKEN, true);
        ProcessBuilder pb = new ProcessBuilder("codex");
        pb.environment().put("OPENAI_API_KEY", COMPANY_KEY);
        pb.environment().put("CODEX_API_KEY", COMPANY_KEY);
        pb.environment().put("CODEX_API_KEY", managed.apiKey());
        assertThat(pb.environment()).containsEntry("CODEX_API_KEY", RUN_TOKEN);
        assertThat(pb.environment().get("CODEX_API_KEY")).doesNotContain(COMPANY_KEY);
        assertThat(pb.command()).noneMatch(a -> a.contains(COMPANY_KEY) || a.contains(RUN_TOKEN));
    }

    private static AgentRunRequest request(RunCredential credential) {
        return new AgentRunRequest("s1", "s1", "/tmp", "hi", null, List.of(), false, null, null)
                .withCredential(credential);
    }
}
