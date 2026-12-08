package com.superagent.runtime.cli;

import com.superagent.core.chat.AgentEventType;
import com.superagent.core.chat.AgentRunRequest;
import com.superagent.core.chat.AgentType;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import com.superagent.core.process.StagedFile;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * OpenCode: the open-source, provider-neutral agent CLI. Headless with {@code opencode run}; the run streams its
 * answer as plain text, so this runner turns the output into text events and the final answer into the result.
 *
 * <p>First cut: sessions are continued with {@code --continue} in the task's own workspace. Tool use follows
 * OpenCode's own approval configuration — this runner never auto-approves it. Provider/model config is OpenCode's
 * own; the company's key and base URL are offered through the usual OpenAI environment variables.
 */
@Component
public class OpenCodeCliAgentRunner extends JsonLineCliRunner {

    /** A model id as OpenCode writes it ({@code provider/model}); anything else must not reach argv. */
    private static final java.util.regex.Pattern MODEL_ID =
            java.util.regex.Pattern.compile("[A-Za-z0-9][A-Za-z0-9._:/-]*");

    public OpenCodeCliAgentRunner(@Value("${superagent.agent.opencode.command:opencode}") String command,
                                  @Value("${superagent.agent.opencode.timeout-seconds:900}") long timeoutSeconds) {
        super(command, timeoutSeconds);
    }

    @Override
    public AgentType type() {
        return AgentType.OPENCODE;
    }

    /** OpenCode can run on its own login/config; a platform key is optional. */
    @Override
    protected String precondition(AgentRunRequest request) {
        return null;
    }

    @Override
    protected List<String> buildCommand(AgentRunRequest request, String resumeId, List<StagedFile> staged) throws IOException {
        List<String> cmd = new ArrayList<>(List.of(command(), "run"));
        String model = request.model();
        if (model != null && !model.isBlank()) {
            String id = model.strip();
            if (!MODEL_ID.matcher(id).matches()) {
                throw new IllegalArgumentException("OpenCode 的模型 id 不合法：" + model);
            }
            cmd.addAll(List.of("-m", id));
        }
        if (!request.isFirstTurn()) {
            cmd.add("--continue"); // the task's workspace holds the conversation it continues
        }
        cmd.add("--"); // the prompt is positional: stop flag parsing before it
        cmd.add(prompt(request, resumeId));
        return cmd;
    }

    @Override
    protected String stdin(AgentRunRequest request, String resumeId) {
        return null; // the prompt is an argument
    }

    @Override
    protected Map<String, String> environment(AgentRunRequest request) {
        Map<String, String> env = new HashMap<>();
        if (request.credential() != null && request.credential().apiKey() != null
                && !request.credential().apiKey().isBlank()) {
            env.put("OPENAI_API_KEY", request.credential().apiKey());
            if (request.credential().baseUrl() != null && !request.credential().baseUrl().isBlank()) {
                env.put("OPENAI_BASE_URL", request.credential().baseUrl());
            }
        }
        return env;
    }

    @Override
    protected LineParser newParser() {
        return new PlainParser();
    }

    /** The answer arrives as text lines; the whole answer becomes the result. */
    private static final class PlainParser implements LineParser {
        private final StringBuilder text = new StringBuilder();

        @Override
        public List<Line> parse(String line) {
            if (line == null || line.isBlank()) {
                return List.of();
            }
            if (!text.isEmpty()) {
                text.append('\n');
            }
            text.append(line);
            return List.of(new Line(AgentEventType.TEXT, line));
        }

        @Override
        public List<Line> finish() {
            return text.isEmpty() ? List.of() : List.of(new Line(AgentEventType.RESULT, text.toString()));
        }
    }
}
