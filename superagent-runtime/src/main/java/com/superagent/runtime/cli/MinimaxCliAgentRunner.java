package com.superagent.runtime.cli;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.superagent.core.chat.AgentRunRequest;
import com.superagent.core.chat.AgentType;
import com.superagent.core.chat.RunCredential;
import com.superagent.core.process.StagedFile;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * MiniMax Code: {@code mcode exec --output-format stream-json}. Key and MCP live in an isolated
 * {@code MINIMAX_DATA_DIR} (config.yaml + mcp.json) so the operator's default data dir is untouched.
 */
@Component
public class MinimaxCliAgentRunner extends JsonLineCliRunner {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String DEFAULT_MODEL = "minimax/MiniMax-M3.1-Flash";

    public MinimaxCliAgentRunner(@Value("${superagent.agent.minimax.command:mcode}") String command,
                                 @Value("${superagent.agent.minimax.timeout-seconds:600}") long timeoutSeconds) {
        super(command, timeoutSeconds);
    }

    @Override
    public AgentType type() {
        return AgentType.MINIMAX;
    }

    @Override
    public void run(AgentRunRequest request, com.superagent.core.chat.AgentEventSink sink,
                                 com.superagent.core.chat.Cancellation cancellation) {
        synchronized (sessionLock(request)) {
            super.run(request, sink, cancellation);
        }
    }

    @Override
    protected List<String> buildCommand(AgentRunRequest request, String resumeId, List<StagedFile> staged) throws IOException {
        stageHome(request, staged);
        List<String> cmd = new ArrayList<>(List.of(command(), "exec",
                "--output-format", "stream-json",
                "--permission", permission(request),
                "--cwd", cwd(request)));
        String model = modelArg(request.model());
        if (model != null) {
            cmd.addAll(List.of("--model", model));
        }
        if (resumeId != null) {
            cmd.addAll(List.of("--session", resumeId));
        } else if (request.systemPromptWithMemory() != null && !request.systemPromptWithMemory().isBlank()) {
            cmd.addAll(List.of("--append-system-prompt", request.systemPromptWithMemory()));
        }
        cmd.add(request.prompt());
        return cmd;
    }

    @Override
    protected String stdin(AgentRunRequest request, String resumeId) {
        return null; // prompt is an argv operand
    }

    /** Its config holds the key (one of the listed exceptions to keys only in the environment): private, removed with the run. */
    @Override
    protected void stageHome(AgentRunRequest request, List<StagedFile> staged) {
        String dataDir = dataDir(request);
        RunCredential credential = request.credential();
        staged.add(StagedFile.text(dataDir + "/config.yaml", configYaml(
                credential == null ? "" : credential.apiKey(), modelArg(request.model()),
                credential == null ? null : credential.baseUrl())));
        staged.add(StagedFile.text(dataDir + "/mcp.json", mcpJson(CodexCliAgentRunner.mcpServers(request))));
    }

    /** skip-permissions → full; writable allowlist → smart; otherwise off (ask needs a TUI). */
    static String permission(AgentRunRequest request) {
        if (request.skipPermissions()) {
            return "full";
        }
        return canWrite(request) ? "smart" : "off";
    }

    /** The path on the machine that runs the CLI; a {@code worker:<id>:} reference is not a directory {@code mcode} can enter. */
    static String cwd(AgentRunRequest request) {
        com.superagent.core.workspace.WorkspaceRef ws =
                com.superagent.core.workspace.WorkspaceRef.of(request.workspaceDir());
        return ws == null ? request.workspaceDir() : ws.root();
    }

    /** {@code MiniMax-M2.1} → {@code minimax/MiniMax-M2.1}; already-qualified ids pass through. */
    static String modelArg(String model) {
        if (model == null || model.isBlank()) {
            return null;
        }
        String m = model.strip();
        return m.contains("/") ? m : "minimax/" + m;
    }

    /**
     * User-level mcp.json under {@code MINIMAX_DATA_DIR}: HTTP MCP as {@code type: http}, stdio as
     * {@code type: stdio} with command/args/env.
     */
    static String mcpJson(List<CodexCliAgentRunner.McpServer> servers) {
        ObjectNode root = JSON.createObjectNode();
        ObjectNode all = root.putObject("mcpServers");
        for (CodexCliAgentRunner.McpServer s : servers) {
            ObjectNode server = all.putObject(s.name());
            if (s.stdio()) {
                server.put("type", "stdio");
                server.put("command", s.command());
                if (!s.args().isEmpty()) {
                    var args = server.putArray("args");
                    s.args().forEach(args::add);
                }
                if (!s.env().isEmpty()) {
                    ObjectNode env = server.putObject("env");
                    s.env().forEach(env::put);
                }
            } else {
                server.put("type", "http");
                server.put("url", s.url());
                if (s.token() != null) {
                    server.putObject("headers").put("Authorization", "Bearer " + s.token());
                }
            }
        }
        return root.toString();
    }

    /** Minimal config.yaml so exec does not need an interactive {@code set-minimax-key}. */
    static String configYaml(String apiKey, String defaultModel) {
        return configYaml(apiKey, defaultModel, null);
    }

    static String configYaml(String apiKey, String defaultModel, String baseUrl) {
        String model = defaultModel == null || defaultModel.isBlank() ? DEFAULT_MODEL : defaultModel;
        String base = baseUrl == null || baseUrl.isBlank() ? ""
                : "  baseURL: " + yamlString(baseUrl.strip()) + "\n";
        return "logLevel: info\n"
                + "defaultModel: " + yamlString(model) + "\n"
                + "minimax_api:\n"
                + "  apiKey: " + yamlString(apiKey) + "\n"
                + base
                + "minimaxModelSource: minimax_api_key\n";
    }

    static String dataDir(AgentRunRequest request) {
        return sessionState(request, "mcode-home"); // its config holds the key: not in the workspace
    }

    static Map<String, String> environment(RunCredential credential, String dataDir) {
        Map<String, String> env = new HashMap<>();
        env.put("MINIMAX_DATA_DIR", dataDir);
        if (credential != null) {
            env.put("MCODE_PROVIDER_API_KEY", credential.apiKey());
            if (credential.baseUrl() != null && !credential.baseUrl().isBlank()) {
                env.put("MCODE_API_BASE_URL", credential.baseUrl().strip());
            }
        }
        return env;
    }

    @Override
    protected Map<String, String> environment(AgentRunRequest request) {
        return environment(request.credential(), dataDir(request));
    }

    @Override
    protected LineParser newParser() {
        return new McodeStreamParser();
    }

    private static String yamlString(String value) {
        // Quote so keys/models with special chars stay literal.
        return "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setKeptSessions(@org.springframework.beans.factory.annotation.Value("${superagent.agent.minimax.keep.enabled:true}") boolean enabled,
                         @org.springframework.beans.factory.annotation.Value("${superagent.agent.minimax.keep.idle-minutes:10}") long idleMinutes,
                         @org.springframework.beans.factory.annotation.Value("${superagent.agent.minimax.keep.max:20}") int max,
                         org.springframework.beans.factory.ObjectProvider<com.superagent.runtime.mcp.McpGrants> grants) {
        keepOverAcp(enabled, new MiniMaxAcpProfile(this), grants.getIfAvailable(), idleMinutes, max);
    }
}
