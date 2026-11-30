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
    private static final String HOST_OPENAI_KEY = "sk-host-openai-inherited";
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

        // Same path as CodexCliAgentRunner.run: ProcessBuilder → applyCredential → start.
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
