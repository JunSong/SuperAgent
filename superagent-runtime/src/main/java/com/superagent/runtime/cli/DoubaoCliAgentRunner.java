package com.superagent.runtime.cli;

import com.superagent.core.chat.AgentRunRequest;
import com.superagent.core.chat.AgentType;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * ByteDance Doubao CLI: {@code doubao -p - --output-format stream-json}. The output matches Claude Code's shape
 * (system/init, stream_event, assistant, result), so {@link ClaudeStreamParser} reads it; unlike Claude, the prompt
 * travels on stdin ({@code -p -} reads the pipe as the whole prompt) and there is no system-prompt flag, so a fresh
 * session carries the system prompt atop the turn.
 *
 * <p>There is no API key: the CLI runs under a Doubao Work account logged in on the machine ({@code doubao login}),
 * so the run's credential is ignored and no environment is set. Token usage is not reported by the CLI (a
 * subscription covers it), so a run books no tokens.
 */
@Component
public class DoubaoCliAgentRunner extends JsonLineCliRunner {

    public DoubaoCliAgentRunner(@Value("${superagent.agent.doubao.command:doubao}") String command,
                                @Value("${superagent.agent.doubao.timeout-seconds:600}") long timeoutSeconds) {
        super(command, timeoutSeconds);
    }

    @Override
    public AgentType type() {
        return AgentType.DOUBAO;
    }

    @Override
    protected List<String> buildCommand(AgentRunRequest request, String resumeId, List<com.superagent.core.process.StagedFile> staged) throws IOException {
        // -p - : the pipe is the whole prompt (the CLI's own limit is 1 MiB of UTF-8 stdin, 262k code points).
        // Headless needs an explicit permission policy or the CLI blocks on a tool: always_allow is the only
        // non-interactive mode (the ask_* ones wait for a human). The CLI's own sandbox still applies, and the
        // Worker's isolation surrounds it — but a per-tool allowlist has no Doubao flag to map onto yet.
        List<String> cmd = new ArrayList<>(List.of(command(), "-p", "-", "--output-format", "stream-json",
                "--permission-mode", "always_allow"));
        if (request.model() != null && !request.model().isBlank()) {
            cmd.addAll(List.of("--model", request.model()));
        }
        if (resumeId != null) {
            cmd.addAll(List.of("--resume", resumeId));
        }
        return cmd;
    }

    @Override
    protected String stdin(AgentRunRequest request, String resumeId) {
        // No --append-system-prompt flag: a fresh session carries the system prompt atop the first turn.
        if (resumeId == null && request.systemPromptWithMemory() != null && !request.systemPromptWithMemory().isBlank()) {
            return request.systemPromptWithMemory() + "\n\n" + request.prompt();
        }
        return request.prompt();
    }

    @Override
    protected Map<String, String> environment(AgentRunRequest request) {
        return Map.of(); // the account's login on this machine is the credential; there is no key to carry
    }

    /** Doubao has no API key at all — the account's login is the credential, so a run without one starts. */
    @Override
    protected String precondition(AgentRunRequest request) {
        return null;
    }

    @Override
    protected LineParser newParser() {
        ClaudeStreamParser claude = new ClaudeStreamParser();
        return new LineParser() {
            @Override
            public List<Line> parse(String line) {
                return claude.parse(line).map(e -> List.of(new Line(e.type(), e.payload()))).orElse(List.of());
            }
            // tokens() stays empty: the CLI reports no usage (a Doubao Work subscription covers the run)
        };
    }
}
