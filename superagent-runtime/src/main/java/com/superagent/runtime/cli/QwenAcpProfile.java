package com.superagent.runtime.cli;

import com.superagent.core.chat.AgentRunRequest;

import java.util.List;

/** Qwen Code's ACP mode ({@code --acp}): the kept pool's view of it. */
final class QwenAcpProfile extends CliAcpProfile {

    QwenAcpProfile(QwenCliAgentRunner runner) {
        super(runner);
    }

    @Override
    public String label() {
        return "qwen";
    }

    @Override
    List<String> command(AgentRunRequest request) {
        return withModel(List.of(runner.command(), "--acp"), "-m", request);
    }
}
