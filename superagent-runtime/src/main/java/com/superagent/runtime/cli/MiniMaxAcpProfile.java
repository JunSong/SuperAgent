package com.superagent.runtime.cli;

import com.superagent.core.chat.AgentRunRequest;

import java.util.List;

/** MiniMax Code's ACP mode ({@code --acp}): the kept pool's view of it. Its config with the key is staged as for a turn. */
final class MiniMaxAcpProfile extends CliAcpProfile {

    MiniMaxAcpProfile(MinimaxCliAgentRunner runner) {
        super(runner);
    }

    @Override
    public String label() {
        return "minimax";
    }

    @Override
    List<String> command(AgentRunRequest request) {
        List<String> cmd = new java.util.ArrayList<>(List.of(runner.command(), "--acp"));
        String model = MinimaxCliAgentRunner.modelArg(request.model());
        if (model != null) {
            cmd.addAll(List.of("--model", model));
        }
        return cmd;
    }
}
