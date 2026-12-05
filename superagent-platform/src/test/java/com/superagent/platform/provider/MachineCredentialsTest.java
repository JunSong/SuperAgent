package com.superagent.platform.provider;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** The model Claude Code is configured to run — what a relay without a model list is offered instead. */
class MachineCredentialsTest {

    @TempDir
    Path tmp;

    private MachineCredentials with(Map<String, String> env, String settingsJson) throws Exception {
        Path claudeDir = tmp.resolve("claude");
        Files.createDirectories(claudeDir);
        if (settingsJson != null) {
            Files.writeString(claudeDir.resolve("settings.json"), settingsJson);
        }
        return new MachineCredentials(env::get, claudeDir, tmp.resolve("codex"));
    }

    @Test
    void theModelComesFromTheCliSettingsAndLosesItsContextWindowHint() throws Exception {
        MachineCredentials mc = with(Map.of(),
                "{\"env\":{\"ANTHROPIC_MODEL\":\"MiniMax-M3[1m]\",\"ANTHROPIC_AUTH_TOKEN\":\"sk-x\"}}");
        assertThat(mc.claudeModel()).isEqualTo("MiniMax-M3");
    }

    @Test
    void theEnvironmentWinsOverTheSettings() throws Exception {
        MachineCredentials mc = with(Map.of("ANTHROPIC_MODEL", "from-env"),
                "{\"env\":{\"ANTHROPIC_MODEL\":\"from-settings\"}}");
        assertThat(mc.claudeModel()).isEqualTo("from-env");
    }

    @Test
    void noModelAnywhereIsNoModel() throws Exception {
        assertThat(with(Map.of(), null).claudeModel()).isNull();
    }

    @Test
    void aVendorKeyInTheClaudeSettingsBelongsToThatVendor() throws Exception {
        MachineCredentials mc = with(Map.of(),
                "{\"env\":{\"ANTHROPIC_BASE_URL\":\"https://open.bigmodel.cn/api/anthropic\","
                        + "\"ANTHROPIC_API_KEY\":\"sk-zhipu\"}}");

        assertThat(mc.find("glm")).extracting(MachineCredentials.Found::apiKey).containsExactly("sk-zhipu");
        assertThat(mc.find("claude")).isEmpty(); // not Claude's key: it is pointed at Zhipu
    }

    @Test
    void theKimiConfigIsRead() throws Exception {
        Path home = Files.createDirectories(tmp.resolve("kimi"));
        Files.writeString(home.resolve("config.toml"),
                "default_model = \"superagent/x\"\n\n[providers.\"superagent\"]\n"
                        + "base_url = \"https://api.moonshot.cn/v1\"\napi_key = \"sk-kimi\"\n");

        MachineCredentials mc = with(Map.of("KIMI_CODE_HOME", home.toString()), null);

        assertThat(mc.find("kimi")).extracting(MachineCredentials.Found::apiKey).contains("sk-kimi");
    }

    @Test
    void anOpenAiCompatibleVendorsEnvKeyIsSentAsBearer() throws Exception {
        MachineCredentials mc = with(Map.of("KIMI_API_KEY", "sk-kimi",
                "KIMI_CODE_HOME", tmp.resolve("kimi").toString()), null);

        assertThat(mc.find("kimi")).extracting(MachineCredentials.Found::bearer).contains(true);
    }
}
