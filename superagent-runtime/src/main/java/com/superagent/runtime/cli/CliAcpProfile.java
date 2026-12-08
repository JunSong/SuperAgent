package com.superagent.runtime.cli;

import com.superagent.core.chat.AgentRunRequest;
import com.superagent.core.process.LaunchedProcess;
import com.superagent.core.process.Placeholders;
import com.superagent.core.process.StagedFile;
import com.superagent.core.usage.TokenUsage;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * The kept pool's view of a CLI that also runs one turn at a time ({@link JsonLineCliRunner}): its ACP command, and
 * otherwise what its turns use: environment, staged home, session ids and the usage it logs.
 */
abstract class CliAcpProfile implements AcpKeptSessions.Profile {
    protected final JsonLineCliRunner runner;

    CliAcpProfile(JsonLineCliRunner runner) {
        this.runner = runner;
    }

    /** The command that starts it speaking ACP on stdin and stdout. */
    abstract List<String> command(AgentRunRequest request);

    /** {@code --model x} after {@code base}, when the run names one. */
    static List<String> withModel(List<String> base, String flag, AgentRunRequest request) {
        List<String> cmd = new ArrayList<>(base);
        if (request.model() != null && !request.model().isBlank()) {
            cmd.addAll(List.of(flag, request.model()));
        }
        return cmd;
    }

    @Override
    public LaunchedProcess start(AgentRunRequest request) throws IOException {
        List<StagedFile> staged = new ArrayList<>();
        runner.stageHome(request, staged);
        // Its MCP servers come over ACP, on stdin: naming the file MCP has its Worker open one and fill it in (protocol 1.13).
        return runner.launch(request, command(request), staged, Map.of("SUPERAGENT_FILES_MCP", Placeholders.FILES_MCP));
    }

    @Override
    public long timeoutSeconds() {
        return runner.timeoutSeconds();
    }

    @Override
    public String savedSession(AgentRunRequest request) {
        return request.isFirstTurn() ? null : runner.sessionOf(request);
    }

    @Override
    public void rememberSession(AgentRunRequest request, String id) {
        runner.rememberSession(request, id);
    }

    @Override
    public Object logsBefore(AgentRunRequest request) {
        return runner.beforeRun(request);
    }

    @Override
    public List<TokenUsage> loggedTokens(AgentRunRequest request, Object before) {
        return runner.loggedTokens(request, before);
    }
}
