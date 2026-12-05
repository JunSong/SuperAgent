package com.superagent.runtime.cli;

import com.superagent.core.chat.AgentRunRequest;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/** Qwen Code's ACP mode ({@code --acp}): the kept pool's view of it. */
final class QwenAcpProfile implements AcpKeptSessions.Profile {
    private final QwenCliAgentRunner runner;

    QwenAcpProfile(QwenCliAgentRunner runner) {
        this.runner = runner;
    }

    @Override
    public String label() {
        return "qwen";
    }

    @Override
    public String homeName() {
        return "qwen-home";
    }

    @Override
    public List<String> command(AgentRunRequest request) {
        List<String> cmd = new ArrayList<>(List.of(runner.command(), "--acp"));
        if (request.model() != null && !request.model().isBlank()) {
            cmd.addAll(List.of("-m", request.model()));
        }
        return cmd;
    }

    @Override
    public Path home(AgentRunRequest request) {
        return CliHomes.session(request, "qwen-home");
    }

    @Override
    public void applyCliPaths(ProcessBuilder pb) {
        runner.applyCliPaths(pb);
    }

    @Override
    public void prepare(ProcessBuilder pb, AgentRunRequest request, Path home) {
        pb.environment().putAll(runner.environment(request));
    }

    @Override
    public long timeoutSeconds() {
        return runner.timeoutSeconds();
    }
}
