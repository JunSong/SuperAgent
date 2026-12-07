package com.superagent.runtime.cli;

import com.superagent.core.chat.AgentRunRequest;

import java.util.List;

/** Gemini's ACP mode ({@code --experimental-acp}): the kept pool's view of it. */
final class GeminiAcpProfile extends CliAcpProfile {

    GeminiAcpProfile(GeminiCliAgentRunner runner) {
        super(runner);
    }

    @Override
    public String label() {
        return "gemini";
    }

    @Override
    List<String> command(AgentRunRequest request) {
        return withModel(List.of(runner.command(), "--experimental-acp"), "--model", request);
    }
}
