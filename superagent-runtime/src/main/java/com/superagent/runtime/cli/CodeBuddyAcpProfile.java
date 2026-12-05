package com.superagent.runtime.cli;

import com.superagent.core.chat.AgentRunRequest;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/** CodeBuddy's ACP mode ({@code --acp}): the kept pool's view of it. */
final class CodeBuddyAcpProfile implements AcpKeptSessions.Profile {
    private final CodeBuddyCliAgentRunner runner;

    CodeBuddyAcpProfile(CodeBuddyCliAgentRunner runner) {
        this.runner = runner;
    }

    @Override
    public String label() {
        return "codebuddy";
    }

    @Override
    public String homeName() {
        return "codebuddy-home";
    }

    @Override
    public List<String> command(AgentRunRequest request) {
        List<String> cmd = new ArrayList<>(List.of(runner.command(), "--acp"));
        if (request.model() != null && !request.model().isBlank()) {
            cmd.addAll(List.of("--model", request.model()));
        }
        return cmd;
    }

    @Override
    public Path home(AgentRunRequest request) {
        return CliHomes.session(request, "codebuddy-home");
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
