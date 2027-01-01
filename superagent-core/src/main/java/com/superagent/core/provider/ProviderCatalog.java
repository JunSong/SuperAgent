package com.superagent.core.provider;

import java.util.List;
import java.util.Optional;

/**
 * Fixed catalogue of mainstream model-vendor CLIs (the runtime engines SuperAgent
 * can call). Static, not user-editable: install/upgrade commands live here in code
 * (never taken from a request), which is what makes the install action safe. Every
 * command is a plain npm install of the vendor's official package — never a piped
 * remote script — and the package names are checked against the vendor's own repo.
 *
 * <p>Two levels: {@code supported} entries are wired into the runtime — tasks and chat
 * run on them, with a live model list and inference checks; the rest are install-only:
 * install, upgrade, version and API keys from the Models page, but nothing runs on them
 * yet. Model lists are deliberately absent here — they are fetched from each CLI / its
 * credentials, because a hard-coded list goes stale in both directions.
 */
public final class ProviderCatalog {

    /** How a vendor's API is reached: its wire protocol, default endpoint and environment variables. */
    public record Access(String protocol, String defaultBaseUrl, String keyEnv, String baseUrlEnv) {
    }

    public static final String ANTHROPIC = "anthropic";
    public static final String OPENAI = "openai";
    /** Gemini's native API ({@code /v1beta/models/*:generateContent}): proxied by the model gateway too. */
    public static final String GEMINI = "gemini";
    /** CodeBuddy's product chat API ({@code /v2/chat/completions}): proxied by the model gateway. */
    public static final String CODEBUDDY = "codebuddy";
    /** MiniMax Code's Anthropic-compatible API ({@code /v1/messages}): proxied by the model gateway. */
    public static final String MINIMAX = "minimax";
    /** Qoder's Responses-style gateway API ({@code /api/v1/responses}): proxied by the model gateway. */
    public static final String QODER = "qoder";
    public static final String OTHER = "other";

    /** The protocols the model gateway proxies (the path segment after {@code /model/}). */
    public static final java.util.Set<String> GATEWAY_PROTOCOLS = java.util.Set.of(
            ANTHROPIC, OPENAI, GEMINI, CODEBUDDY, MINIMAX, QODER);

    /**
     * One catalogue entry. {@code authFiles}/{@code authEnvVars} are the heuristic
     * signals for "is authenticated" (presence of a credentials file or env var).
     * {@code minNode} is the package's own {@code engines.node} floor (null = no Node needed);
     * {@code preview} marks a vendor release that isn't stable yet.
     */
    public record Entry(
            String key,
            String name,
            String cli,
            boolean supported,
            String installCommand,
            String upgradeCommand,
            List<String> versionArgs,
            String npmPackage,
            List<String> authFiles,
            List<String> authEnvVars,
            String minNode,
            boolean preview,
            Access access) {

        public boolean installable() {
            return installCommand != null;
        }
    }

    private static Entry npmEntry(String key, String name, String cli, boolean supported, String npmPackage,
                                  String minNode, boolean preview, List<String> authFiles, Access access) {
        // Install and upgrade are the same command: always the latest published release.
        String latest = "npm install -g " + npmPackage + "@latest --no-fund --no-audit";
        return new Entry(key, name, cli, supported, latest, latest, List.of("--version"), npmPackage, authFiles,
                access.keyEnv() == null ? List.of() : List.of(access.keyEnv()), minNode, preview, access);
    }

    private static final List<Entry> ENTRIES = List.of(
            npmEntry("claude", "Claude Code", "claude", true, "@anthropic-ai/claude-code", "22.0.0", false,
                    List.of("~/.claude/.credentials.json", "~/.claude.json"),
                    new Access(ANTHROPIC, "https://api.anthropic.com", "ANTHROPIC_API_KEY", "ANTHROPIC_BASE_URL")),
            npmEntry("codex", "OpenAI Codex", "codex", true, "@openai/codex", "16.0.0", false,
                    List.of("~/.codex/auth.json"), new Access(OPENAI, "https://api.openai.com/v1", "OPENAI_API_KEY", null)),
            // DeepSeek Harness: an agent harness; still a release candidate. Speaks Anthropic's protocol.
            npmEntry("deepseek", "DeepSeek Harness", "dsh", true, "@deepseek-ai/dsh", "24.9.0", true, List.of(),
                    new Access(ANTHROPIC, "https://api.deepseek.com/anthropic", "DEEPSEEK_API_KEY", "DEEPSEEK_BASE_URL")),
            // Zhipu ships no agent CLI: GLM runs on Claude Code against Zhipu's Anthropic-compatible endpoint.
            npmEntry("glm", "GLM（智谱）", "claude", true, "@anthropic-ai/claude-code", "22.0.0", false, List.of(),
                    new Access(ANTHROPIC, "https://open.bigmodel.cn/api/anthropic", "ZHIPU_API_KEY", null)),
            // Moonshot's maintained CLI; the older Python kimi-cli is archived.
            npmEntry("kimi", "Kimi Code", "kimi", true, "@moonshot-ai/kimi-code", "22.19.0", false, List.of(),
                    new Access(OPENAI, "https://api.moonshot.cn/v1", "KIMI_API_KEY", "KIMI_CODE_BASE_URL")),
            npmEntry("qwen", "Qwen Code", "qwen", true, "@qwen-code/qwen-code", "22.0.0", false, List.of(),
                    new Access(OPENAI, "https://dashscope.aliyuncs.com/compatible-mode/v1", "DASHSCOPE_API_KEY", null)),
            // Grok Build: xAI's agent CLI. It has no command-line MCP configuration, so its runner speaks ACP
            // (grok agent stdio), where MCP servers are injected per session — the only way its per-turn
            // bearer token can reach SuperAgent's own MCP endpoint.
            npmEntry("grok", "Grok Build", "grok", true, "@xai-official/grok", "20.0.0", false,
                    List.of("~/.grok/auth.json"), new Access(OPENAI, "https://api.x.ai/v1", "XAI_API_KEY", "XAI_BASE_URL")),
            // CodeBuddy: Claude-shaped stream-json. No public OpenAI /models on a fixed base URL — model list is
            // the built-in catalogue; inference is CLI --version (key check) plus a short -p turn (per model).
            npmEntry("codebuddy", "CodeBuddy Code（腾讯）", "codebuddy", true, "@tencent-ai/codebuddy-code", "18.0.0", false,
                    List.of(), new Access(CODEBUDDY, null, "CODEBUDDY_API_KEY", "CODEBUDDY_BASE_URL")),
            // Gemini: MCP lives in <GEMINI_CLI_HOME>/.gemini/settings.json (no --mcp-config flag).
            npmEntry("gemini", "Gemini CLI", "gemini", true, "@google/gemini-cli", "20.0.0", false,
                    List.of(), new Access(GEMINI, "https://generativelanguage.googleapis.com", "GEMINI_API_KEY",
                            "GOOGLE_GEMINI_BASE_URL")),
            // MiniMax Code: headless mcode exec; key via MCODE_PROVIDER_API_KEY into an isolated MINIMAX_DATA_DIR.
            npmEntry("minimax", "MiniMax Code", "mcode", true, "@minimax-ai/code", "22.19.0", false,
                    List.of(), new Access(MINIMAX, null, "MCODE_PROVIDER_API_KEY", "MCODE_API_BASE_URL")),
            // Qoder CN (Alibaba): subscription coding CLI, its own CN distribution (config dir ~/.qoder-cn,
            // endpoints *.qoder.com.cn). Headless auth is a personal access token in QODERCN_PERSONAL_ACCESS_TOKEN;
            // the CLI is Claude Code-shaped (stream-json, --mcp-config, --allowed-tools) but spells its flags the
            // CN way (--allowed-tools with commas, --yolo for a full pass). The executable is the CLI bundle
            // (qoderclicn), not the documented qodercn dispatcher: that one hands the command to the Qoder IDE
            // when it finds one, which is no use for a headless run.
            npmEntry("qoder", "Qoder CN（阿里）", "qoderclicn", true, "@qodercn-ai/qoderclicn", "20.18.1", true,
                    // The key's address, when set, is an enterprise Dedicated instance (https://<name>.vpc.qoder.com.cn).
                    List.of(), new Access(QODER, null, "QODERCN_PERSONAL_ACCESS_TOKEN", "QODERCN_VPC_ENDPOINT")),
            // OpenCode: an open-source, provider-neutral agent CLI; headless with `opencode run`. It brings its own
            // provider config, so a company can point it at a relay or a local model.
            npmEntry("opencode", "OpenCode", "opencode", true, "opencode-ai", "22.0.0", true, List.of(),
                    new Access(OPENAI, "https://api.openai.com/v1", "OPENAI_API_KEY", "OPENAI_BASE_URL")),
            // Doubao (ByteDance): a subscription CLI under a Doubao Work account — `doubao login` scans a QR code
            // (optionally `--qr=png` to relay the code), and there is no API key at all: a company that subscribed
            // to Doubao Work manages seats and quota in Doubao's admin console, and each member's login is the
            // credential. Login state lives under a per-user directory, so the signal is the CLI itself
            // (`doubao auth status`, see ProviderProbe.doubaoLoggedIn), not a fixed credentials file.
            npmEntry("doubao", "豆包（字节跳动）", "doubao", true, "@bytedance/doubao-cli", "18.0.0", false,
                    List.of(), new Access(OTHER, null, null, null)));

    public static List<Entry> all() {
        return ENTRIES;
    }

    public static Optional<Entry> find(String key) {
        return ENTRIES.stream().filter(e -> e.key().equals(key)).findFirst();
    }

    private ProviderCatalog() {
    }
}
