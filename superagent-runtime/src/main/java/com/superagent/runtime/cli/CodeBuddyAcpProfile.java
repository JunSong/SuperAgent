package com.superagent.runtime.cli;

import com.superagent.core.chat.AgentRunRequest;

import java.util.List;

/** CodeBuddy's ACP mode ({@code --acp}): the kept pool's view of it. */
final class CodeBuddyAcpProfile extends CliAcpProfile {

    CodeBuddyAcpProfile(CodeBuddyCliAgentRunner runner) {
        super(runner);
    }

    @Override
    public String label() {
        return "codebuddy";
    }

    @Override
    List<String> command(AgentRunRequest request) {
        return withModel(List.of(runner.command(), "--acp"), "--model", request);
    }
}
