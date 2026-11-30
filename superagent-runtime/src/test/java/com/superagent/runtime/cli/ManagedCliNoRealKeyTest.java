package com.superagent.runtime.cli;

import com.superagent.core.chat.AgentRunRequest;
import com.superagent.core.chat.RunCredential;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * When a CLI is managed, the process only sees a gateway run token — never the company key.
 * One representative case per managed-eligible runner (env / argv / run config as applicable).
 */
class ManagedCliNoRealKeyTest {

    private static final String COMPANY_KEY = "sk-company-secret-never-in-cli";
    private static final String HOST_OPENAI_KEY = "sk-host-openai-inherited";
    private static final String HOST_ANTHROPIC_KEY = "sk-host-anthropic-inherited";
    private static final String RUN_TOKEN = "run-token-abc123";
    private static final String GATEWAY = "http://gateway.example:18080/api/v1/gateway/model/anthropic";
    private static final String GATEWAY_OPENAI = "http://gateway.example:18080/api/v1/gateway/model/openai";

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
    void glmManagedUsesIsolatedConfigDirAndTokenNotCompanyKey() throws Exception {
        RunCredential managed = new RunCredential("run-1", GATEWAY, RUN_TOKEN, true);
        Path glmHome = tmp.resolve("glm-home");
        GlmCliAgentRunner glm = new GlmCliAgentRunner("claude", 60, glmHome.toString());
        ProcessBuilder pb = new ProcessBuilder("claude");
        pb.environment().put("ANTHROPIC_API_KEY", HOST_ANTHROPIC_KEY);
        pb.environment().put("ANTHROPIC_AUTH_TOKEN", COMPANY_KEY);
        glm.applyEnvironment(pb, request(managed));

        Map<String, String> env = pb.environment();
        assertThat(env).containsEntry("ANTHROPIC_AUTH_TOKEN", RUN_TOKEN)
                .containsEntry("ANTHROPIC_BASE_URL", GATEWAY)
                .containsEntry("CLAUDE_CONFIG_DIR", glmHome.toAbsolutePath().normalize().toString())
                .doesNotContainKey("ANTHROPIC_API_KEY");
        assertThat(env.values()).noneMatch(v -> v != null && (v.contains(COMPANY_KEY) || v.contains(HOST_ANTHROPIC_KEY)));

        Path settings = ClaudeCliAgentRunner.writeRunSettings(request(managed));
        assertThat(Files.readString(settings)).contains(RUN_TOKEN).doesNotContain(COMPANY_KEY);
        List<String> cmd = glm.buildCommand(request(managed), null, settings);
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
    void qwenManagedCredentialUsesTokenNotCompanyKey() {
        RunCredential managed = new RunCredential("run-1", GATEWAY_OPENAI, RUN_TOKEN, true);
        Map<String, String> env = new QwenCliAgentRunner("qwen", 60).environment(request(managed));
        assertThat(env).containsEntry("OPENAI_API_KEY", RUN_TOKEN)
                .containsEntry("OPENAI_BASE_URL", GATEWAY_OPENAI);
        assertThat(env.values()).noneMatch(v -> v != null && v.contains(COMPANY_KEY));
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

    @Test
    void grokManagedClearsHostKeyFromEnvAndKeepsTokenOutOfArgv(@TempDir Path dir) throws Exception {
        RunCredential managed = new RunCredential("run-1", GATEWAY_OPENAI, RUN_TOKEN, true);
        Path envLog = dir.resolve("env.log");
        Path argvLog = dir.resolve("argv.log");
        Path fake = dir.resolve("grok");
        Files.writeString(fake, "#!/bin/sh\n"
                + "printf 'XAI_API_KEY=%s\\n' \"${XAI_API_KEY-}\" > '" + envLog + "'\n"
                + "printf 'GROK_XAI_API_BASE_URL=%s\\n' \"${GROK_XAI_API_BASE_URL-}\" >> '" + envLog + "'\n"
                + "printf 'GROK_MODELS_BASE_URL=%s\\n' \"${GROK_MODELS_BASE_URL-}\" >> '" + envLog + "'\n"
                + "printf '%s\\n' \"$*\" > '" + argvLog + "'\n"
                + "# Minimal ACP so the runner exits cleanly after initialize fails / EOF\n"
                + "cat >/dev/null\n");
        fake.toFile().setExecutable(true);

        Map<String, String> env = new HashMap<>();
        env.put("XAI_API_KEY", COMPANY_KEY);
        env.put("OPENAI_API_KEY", HOST_OPENAI_KEY);
        GrokAcpAgentRunner.applyCredential(env, managed);
        assertThat(env).containsEntry("XAI_API_KEY", RUN_TOKEN)
                .containsEntry("GROK_XAI_API_BASE_URL", GATEWAY_OPENAI)
                .doesNotContainKey("GROK_MODELS_BASE_URL")
                .doesNotContainKey("OPENAI_API_KEY");
        assertThat(env.values()).noneMatch(v -> v != null && (v.contains(COMPANY_KEY) || v.contains(HOST_OPENAI_KEY)));

        ProcessBuilder pb = new ProcessBuilder(fake.toString(), "agent", "stdio").directory(dir.toFile());
        pb.environment().put("XAI_API_KEY", COMPANY_KEY);
        pb.environment().put("OPENAI_API_KEY", HOST_OPENAI_KEY);
        GrokAcpAgentRunner.applyCredential(pb.environment(), managed);
        Process process = pb.start();
        process.getOutputStream().close();
        assertThat(process.waitFor(10, java.util.concurrent.TimeUnit.SECONDS)).isTrue();

        String envDump = Files.readString(envLog);
        assertThat(envDump).contains("XAI_API_KEY=" + RUN_TOKEN)
                .contains("GROK_XAI_API_BASE_URL=" + GATEWAY_OPENAI)
                .doesNotContain(COMPANY_KEY)
                .doesNotContain(HOST_OPENAI_KEY);
        assertThat(Files.readString(argvLog)).contains("agent").contains("stdio")
                .doesNotContain(COMPANY_KEY).doesNotContain(RUN_TOKEN);
    }

    @Test
    void codexManagedRunClearsInheritedVendorKeysAndKeepsTokenOutOfArgv(@TempDir Path dir) throws Exception {
        RunCredential managed = new RunCredential("run-1", GATEWAY_OPENAI, RUN_TOKEN, true);
        Path envLog = dir.resolve("env.log");
        Path argvLog = dir.resolve("argv.log");
        Path fake = dir.resolve("codex");
        // Controlled child: assert only these keys; do not log the full environment.
        Files.writeString(fake, "#!/bin/sh\n"
                + "printf 'CODEX_API_KEY=%s\\n' \"${CODEX_API_KEY-}\" > '" + envLog + "'\n"
                + "printf 'OPENAI_API_KEY=%s\\n' \"${OPENAI_API_KEY-}\" >> '" + envLog + "'\n"
                + "printf '%s\\n' \"$*\" > '" + argvLog + "'\n"
                + "cat >/dev/null\n");
        fake.toFile().setExecutable(true);

        AgentRunRequest req = new AgentRunRequest("s1", "s1", dir.toString(), "hi", null, List.of(), false, null, null)
                .withCredential(managed);
        List<String> cmd = new CodexCliAgentRunner(fake.toString(), 30).buildCommand(req, null);
        assertThat(String.join(" ", cmd))
                .contains(GATEWAY_OPENAI)
                .doesNotContain(COMPANY_KEY)
                .doesNotContain(HOST_OPENAI_KEY)
                .doesNotContain(RUN_TOKEN);

        ProcessBuilder pb = new ProcessBuilder(cmd).directory(dir.toFile());
        pb.environment().put("OPENAI_API_KEY", HOST_OPENAI_KEY);
        pb.environment().put("CODEX_API_KEY", COMPANY_KEY);
        CodexCliAgentRunner.applyCredential(pb, managed);
        Process process = pb.start();
        try (var stdin = process.getOutputStream()) {
            stdin.write("hi".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        }
        assertThat(process.waitFor(10, java.util.concurrent.TimeUnit.SECONDS)).isTrue();

        String envDump = Files.readString(envLog);
        String argv = Files.readString(argvLog);
        assertThat(envDump).contains("CODEX_API_KEY=" + RUN_TOKEN)
                .doesNotContain(COMPANY_KEY)
                .doesNotContain(HOST_OPENAI_KEY);
        assertThat(envDump.lines().filter(l -> l.startsWith("OPENAI_API_KEY=")).findFirst())
                .hasValue("OPENAI_API_KEY=");
        assertThat(argv).doesNotContain(COMPANY_KEY).doesNotContain(HOST_OPENAI_KEY).doesNotContain(RUN_TOKEN);
    }

    private static AgentRunRequest request(RunCredential credential) {
        return new AgentRunRequest("s1", "s1", "/tmp", "hi", null, List.of(), false, null, null)
                .withCredential(credential);
    }
}
