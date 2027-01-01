package com.superagent.runtime.cli;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.superagent.core.chat.AgentEventType;
import com.superagent.core.chat.AgentRunRequest;
import com.superagent.core.chat.AgentType;
import com.superagent.core.workspace.WorkspaceRef;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * ByteDance Doubao CLI: {@code doubao -p - --output-format stream-json}. The output is Claude Code's shape
 * (system/init, stream_event, assistant, user, result), so {@link ClaudeStreamParser} reads most of it — with three
 * differences the parser here makes up for (see {@link #newParser()}). Unlike Claude, the prompt travels on stdin
 * ({@code -p -} reads the pipe as the whole prompt) and there is no system-prompt flag, so a fresh session carries
 * the system prompt atop the turn.
 *
 * <p>There is no API key: the CLI runs under a Doubao Work account logged in on the machine ({@code doubao login}),
 * so the run's credential is ignored and no environment is set. Token usage is not reported by the CLI (a
 * subscription covers it), so a run books no tokens.
 *
 * <p>What Doubao can't be told, and so isn't enforced here: which tools a turn may use, and where a run may read
 * and write. {@link #permissionMode} is the closest its two modes come, and neither confines anything (probed on
 * 2.42.1); the platform's MCP tools have no {@code -p} flag to ride (its ACP mode is the way, as for grok). Doubao
 * also keeps a workspace of its own under the account's directory, which a run can still read: {@code -C} says where
 * relative paths land, not where the model may look or an absolute path may write.
 *
 * <p>Runs on one machine are not independent either: the first doubao process started brings up a service every
 * later run talks to (probed: a second run had no child processes of its own), so ending that first run ends the
 * others — exit 3, no stream, {@code auth_unavailable}. A Worker that can cancel or time a run out has to run doubao
 * one at a time.
 */
@Component
public class DoubaoCliAgentRunner extends JsonLineCliRunner {

    private static final ObjectMapper JSON = new ObjectMapper();

    static final String ALWAYS_ALLOW = "always_allow";
    static final String ASK_RISKY = "ask_risky";
    /** What the platform grants a read-only turn (the same set TaskService gives one). */
    private static final Set<String> READ_ONLY_TOOLS = Set.of("Read", "Grep", "Glob");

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
        List<String> cmd = new ArrayList<>();
        cmd.add(command());
        // -C is where Doubao's own tools resolve relative paths, and the process's working directory is not enough:
        // without it a run writes into the account's workspace (…/doubao_cli/agent_mode/<user>/workspace), one
        // directory for every conversation on the machine, and nothing reaches the task's workspace. With --resume
        // the session follows this directory too rather than the one it was started in. It is not a boundary: an
        // absolute path still writes wherever the account can.
        WorkspaceRef workspace = WorkspaceRef.of(request.workspaceDir());
        if (workspace != null) {
            cmd.addAll(List.of("-C", Path.of(workspace.root()).toString()));
        }
        // -p - : the pipe is the whole prompt (the CLI's own limit is 1 MiB of UTF-8 stdin, 262k code points).
        cmd.addAll(List.of("-p", "-", "--output-format", "stream-json", "--permission-mode", permissionMode(request)));
        if (request.model() != null && !request.model().isBlank()) {
            cmd.addAll(List.of("--model", request.model()));
        }
        if (request.effort() != null && !request.effort().isBlank()) {
            cmd.addAll(List.of("--effort", request.effort())); // the platform's levels are all Doubao's
        }
        if (resumeId != null) {
            cmd.addAll(List.of("--resume", resumeId));
        }
        return cmd;
    }

    /**
     * Doubao has no tool allowlist, so the platform's tiers map onto its two modes that don't wait for a person.
     * A working turn — tools granted, or the full pass — runs {@code always_allow}: the only mode in which headless
     * work gets done. A read-only turn, and an empty allowlist (which denies every tool), runs {@code ask_risky}:
     * with nobody to approve, Doubao drops its own file-writing tools (Write, Edit) where they stand. That is all it
     * buys. Neither mode confines anything (probed on 2.42.1, Windows): a shell command isn't risky to Doubao, so a
     * read-only turn writes through Bash all the same, and under {@code always_allow} a shell command wrote outside
     * {@code -C}. The platform's tiers are a convention this run doesn't hear; what would confine it is a Worker
     * sandbox. The calls are in the run log — nothing stops them.
     */
    static String permissionMode(AgentRunRequest request) {
        return request.skipPermissions() || !readOnly(request.allowedTools()) ? ALWAYS_ALLOW : ASK_RISKY;
    }

    /** True when every tool granted is one a read-only turn gets; an empty list is a turn that was granted none. */
    static boolean readOnly(List<String> allowedTools) {
        if (allowedTools == null || allowedTools.isEmpty()) {
            return true;
        }
        for (String rule : allowedTools) {
            String r = rule == null ? "" : rule.strip();
            int paren = r.indexOf('('); // Bash(git:*) is Bash
            if (!READ_ONLY_TOOLS.contains((paren >= 0 ? r.substring(0, paren) : r).strip())) {
                return false;
            }
        }
        return true;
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

    /**
     * {@link ClaudeStreamParser} over the same stream, plus what Doubao says differently from Claude Code — all
     * three read off captured runs (CLI 2.42.1, in test resources {@code doubao/}):
     * a tool call comes only as a whole assistant message (there are no partial events for it), where the Claude
     * parser shows tool calls from the partial events alone; and the result is {@code {type: text, content: …}}
     * where Claude Code's is the text itself. Left as is, a run would show a tool's result and never its call —
     * not in the run log, not counted, not audited — and would end with an empty result.
     */
    @Override
    protected LineParser newParser() {
        ClaudeStreamParser claude = new ClaudeStreamParser();
        return new LineParser() {
            @Override
            public List<Line> parse(String line) {
                List<Line> out = new ArrayList<>();
                claude.parse(line).ifPresent(e -> out.add(new Line(e.type(), e.payload())));
                String text = line == null ? "" : line.strip();
                JsonNode root = null;
                if (text.startsWith("{")) { // the CLI's own log lines share stdout
                    try {
                        root = JSON.readTree(text);
                    } catch (IOException ignored) {
                        // not JSON after all: what the Claude parser made of the line stands
                    }
                }
                if (root == null) {
                    return out;
                }
                String type = root.path("type").asText("");
                if ("assistant".equals(type)) {
                    for (JsonNode block : root.path("message").path("content")) {
                        if ("tool_use".equals(block.path("type").asText(""))) {
                            out.add(new Line(AgentEventType.TOOL_USE, block.path("name").asText("tool")));
                        }
                    }
                } else if ("result".equals(type)) {
                    JsonNode content = root.path("result").path("content");
                    if (content.isTextual() && !content.asText("").isBlank()) {
                        for (int i = 0; i < out.size(); i++) {
                            Line e = out.get(i); // an error's own words (the CLI's errors[]) are kept as they are
                            if ((e.type() == AgentEventType.RESULT || e.type() == AgentEventType.ERROR)
                                    && (e.payload() == null || e.payload().isBlank())) {
                                out.set(i, new Line(e.type(), content.asText()));
                            }
                        }
                    }
                }
                return out;
            }
            // tokens() stays empty: the CLI reports no usage (a Doubao Work subscription covers the run)
        };
    }
}
