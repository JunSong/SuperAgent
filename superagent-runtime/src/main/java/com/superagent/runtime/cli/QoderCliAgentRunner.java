package com.superagent.runtime.cli;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.superagent.core.chat.AgentRunRequest;
import com.superagent.core.chat.AgentType;
import com.superagent.core.chat.RunCredential;
import com.superagent.core.process.Placeholders;
import com.superagent.core.process.StagedFile;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Alibaba Qoder CN: {@code qodercli -p --output-format stream-json}. The CLI is a Claude Code clone — the same flags
 * ({@code --model}, {@code --resume}, {@code --append-system-prompt}, {@code --allowed-tools}, {@code --mcp-config},
 * {@code --permission-mode}) and the same stream-json events — so {@link ClaudeStreamParser} reads its output.
 *
 * <p>The CN site is picked with {@code QWEN_QODER_REGION=cn} and authenticates with a personal access token in
 * {@code QODERCN_PERSONAL_ACCESS_TOKEN}: with it set the CLI runs headless (its "qoder-pat" mode) instead of opening
 * a browser for a login. The token travels in the environment, never in argv, and the CLI's own config lives in an
 * isolated directory per session, so the operator's {@code ~/.qoder-cn} stays untouched. {@code NO_BROWSER=1} keeps a
 * missing token from hanging the run on a login prompt.
 */
@Component
public class QoderCliAgentRunner extends JsonLineCliRunner {

    /**
     * The personal access token — the key this provider pools. The CN CLI reads it from
     * {@code QODERCN_PERSONAL_ACCESS_TOKEN} and runs headless (no browser) when it is set.
     */
    public static final String PAT_ENV = "QODERCN_PERSONAL_ACCESS_TOKEN";
    /** The CN CLI's user config root; pointed at an isolated directory so the operator's own stays untouched. */
    public static final String CONFIG_DIR_ENV = "QODERCN_CONFIG_DIR";
    /**
     * An enterprise Dedicated (专属版) organization's own instance. Its tokens only authenticate there: without this
     * the CLI asks the public gateway, which rejects them. The CLI takes the instance name or its full domain.
     */
    public static final String VPC_ENV = "QODERCN_VPC_ENDPOINT";
    /** The CLI's model gateway (models list + inference); the model gateway lease puts its address here. */
    public static final String GATEWAY_BASE_ENV = "QWEN_QODER_GATEWAY_BASE_URL";
    /** The domain a Dedicated instance lives under: {@code <instance>.vpc.qoder.com.cn}. */
    public static final String VPC_DOMAIN = ".vpc.qoder.com.cn";

    /**
     * What every Qoder call needs: the token, and the Dedicated instance when the key's address names one. Shared by
     * runs, the model list and the key check, so they never disagree about where a token is sent. A managed run's
     * credential (bearer = run token) carries the model gateway address instead, which the CLI reads as its base URL.
     */
    public static Map<String, String> credentialEnv(RunCredential credential) {
        Map<String, String> env = new HashMap<>();
        env.put("NO_BROWSER", "1");   // a missing token must fail the run, not wait for a browser
        if (credential != null) {
            env.put(PAT_ENV, credential.apiKey());
            if (credential.baseUrl() != null && !credential.baseUrl().isBlank()) {
                env.put(credential.bearer() ? GATEWAY_BASE_ENV : VPC_ENV, credential.baseUrl().strip());
            }
        }
        return env;
    }

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(QoderCliAgentRunner.class);

    public QoderCliAgentRunner(@Value("${superagent.agent.qoder.command:qoderclicn}") String command,
                                @Value("${superagent.agent.qoder.timeout-seconds:600}") long timeoutSeconds) {
        super(command, timeoutSeconds);
    }

    /**
     * A conversation's CLI stays running between its turns (each message on stdin as stream-json, as Claude Code's):
     * starting it again costs seconds every turn, most on an employee's computer.
     */
    @org.springframework.beans.factory.annotation.Autowired
    void setKept(@Value("${superagent.agent.qoder.kept.enabled:true}") boolean enabled,
                 @Value("${superagent.agent.qoder.kept.idle-minutes:10}") long idleMinutes,
                 @Value("${superagent.agent.qoder.kept.max:20}") int max,
                 org.springframework.beans.factory.ObjectProvider<com.superagent.runtime.mcp.McpGrants> grants) {
        keepOverStreamJson(enabled, grants.getIfAvailable(), idleMinutes, max);
    }

    /** Takes the platform's tools as a flag on each run, so the CLI's own login on the machine is enough. */
    @Override
    public boolean runsOnOwnSignIn() {
        return true;
    }

    @Override
    public AgentType type() {
        return AgentType.QODER;
    }

    @Override
    protected List<String> buildCommand(AgentRunRequest request, String resumeId, List<StagedFile> staged) throws IOException {
        List<String> cmd = new ArrayList<>(List.of(command(), "-p", "--output-format", "stream-json",
                "--include-partial-messages"));
        if (request.model() != null && !request.model().isBlank()) {
            cmd.addAll(List.of("--model", request.model()));
        }
        if (resumeId != null) {
            cmd.addAll(List.of("--resume", resumeId));
        } else if (request.systemPromptWithMemory() != null && !request.systemPromptWithMemory().isBlank()) {
            cmd.addAll(List.of("--append-system-prompt", notAnOption(request.systemPromptWithMemory())));
        }
        // The CLI's own permission model: full pass only when asked for, otherwise the allowlist it was given
        // (the CN CLI takes the allowlist comma-separated).
        if (request.skipPermissions()) {
            log.warn("session {} starting with --yolo: the agent may run any tool without approval. Enable "
                    + "superagent.agent.skip-permissions only in an isolated sandbox.", request.sessionId());
            cmd.add("--yolo");
        } else if (request.allowedTools() != null && !request.allowedTools().isEmpty()) {
            cmd.addAll(List.of("--allowed-tools", String.join(",", request.allowedTools())));
        }
        String mcp = request.mcpConfig();
        if (mcp != null && !mcp.isBlank()) {
            staged.add(StagedFile.text(Placeholders.run("mcp.json"), mcp));
            cmd.addAll(List.of("--mcp-config", Placeholders.run("mcp.json"), "--strict-mcp-config"));
        }
        return cmd; // the prompt goes on stdin: in argv one starting with "-" is taken for an unknown option
    }

    /**
     * The CLI reads any argument starting with "-" as an option, even an option's value and even after "--": such a
     * value (memory opening with "---") goes with a leading newline.
     */
    static String notAnOption(String value) {
        return value.startsWith("-") ? "\n" + value : value;
    }

    @Override
    protected String stdin(AgentRunRequest request, String resumeId) {
        return request.prompt(); // the system prompt travels in --append-system-prompt
    }

    @Override
    protected Map<String, String> environment(AgentRunRequest request) {
        Map<String, String> env = credentialEnv(request.credential());
        if (!request.localAccount()) {
            env.put(CONFIG_DIR_ENV, configDir(request)); // on their own computer: their own ~/.qoder-cn and its login
        }
        return env;
    }

    /** The CLI's own config, isolated per session so the operator's {@code ~/.qoder-cn} stays untouched. */
    static String configDir(AgentRunRequest request) {
        return sessionState(request, "qoder-home");
    }

    @Override
    protected LineParser newParser() {
        ClaudeStreamParser claude = new ClaudeStreamParser();
        return new LineParser() {
            private JsonNode usage;
            private JsonNode modelUsage;

            @Override
            public List<Line> parse(String line) {
                if (line.contains("\"result\"")) {
                    try {
                        JsonNode root = JSON.readTree(line);
                        if ("result".equals(root.path("type").asText()) && root.path("usage").isObject()) {
                            usage = root.path("usage");
                            modelUsage = root.path("modelUsage").isObject() ? root.path("modelUsage") : null;
                        }
                    } catch (Exception ignored) {
                        // not JSON: the Claude parser skips it too
                    }
                }
                return claude.parse(line).map(e -> List.of(new Line(e.type(), e.payload()))).orElse(List.of());
            }

            /**
             * The CN CLI bills in credits and reports its tokens as 0: its result names each model it ran on (the
             * model it really used, e.g. "auto", not the one asked for) with that model's credits.
             */
            @Override
            public List<com.superagent.core.usage.TokenUsage> tokens(String model) {
                if (modelUsage != null && modelUsage.size() > 0) {
                    List<com.superagent.core.usage.TokenUsage> out = new java.util.ArrayList<>();
                    modelUsage.properties().forEach(e -> out.add(byModel(e.getKey(), e.getValue())));
                    return out;
                }
                return usage == null ? List.of()
                        : List.of(new com.superagent.core.usage.TokenUsage(model, Tokens.n(usage, "input_tokens"),
                                Tokens.n(usage, "cache_read_input_tokens"), Tokens.n(usage, "cache_creation_input_tokens"),
                                0, Tokens.n(usage, "output_tokens"), 0, null));
            }
        };
    }

    static com.superagent.core.usage.TokenUsage byModel(String model, JsonNode m) {
        JsonNode c = m.path("credits");
        return new com.superagent.core.usage.TokenUsage(model, Tokens.n(m, "inputTokens"), Tokens.n(m, "cacheReadInputTokens"),
                Tokens.n(m, "cacheCreationInputTokens"), 0, Tokens.n(m, "outputTokens"), 0, null, 0, 0,
                c.isNumber() && c.asDouble() > 0 ? c.asDouble() : null);
    }
}
