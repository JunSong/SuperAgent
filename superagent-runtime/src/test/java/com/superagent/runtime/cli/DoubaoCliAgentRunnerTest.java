package com.superagent.runtime.cli;

import com.superagent.core.chat.AgentEventType;
import com.superagent.core.chat.AgentRunRequest;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** Verifies the Doubao wire mapping against lines captured from {@code doubao -p - --output-format stream-json}. */
class DoubaoCliAgentRunnerTest {

    private final DoubaoCliAgentRunner runner = new DoubaoCliAgentRunner("doubao", 600);

    /** A fresh headless run: prompt on stdin, stream-json out, the CLI's only non-interactive permission mode. */
    @Test
    void freshRunCarriesStreamJsonAndHeadlessPermissions() throws Exception {
        AgentRunRequest request = new AgentRunRequest("s", null, "/w", "do it", "seed-2-2-preview",
                List.of(), false, null, null);
        List<String> cmd = runner.buildCommand(request, null, new ArrayList<>());
        assertThat(cmd).containsExactly("doubao", "-p", "-", "--output-format", "stream-json",
                "--permission-mode", "always_allow", "--model", "seed-2-2-preview");
    }

    /** A resumed run names the CLI's own session id; no model flag when the task didn't pick one. */
    @Test
    void resumedRunResumesTheCliSession() throws Exception {
        AgentRunRequest request = new AgentRunRequest("s", "38462510199441666", "/w", "go on", null,
                List.of(), false, null, null);
        assertThat(runner.buildCommand(request, "38462510199441666", new ArrayList<>()))
                .contains("--resume", "38462510199441666")
                .doesNotContain("--model");
    }

    /** Doubao has no system-prompt flag: a fresh session carries it atop the turn; a resumed one is just the turn. */
    @Test
    void systemPromptRidesTheFirstTurn() {
        AgentRunRequest fresh = new AgentRunRequest("s", null, "/w", "hi", null, List.of(), false, null,
                "You are careful.");
        assertThat(runner.stdin(fresh, null)).isEqualTo("You are careful.\n\nhi");
        AgentRunRequest resumed = new AgentRunRequest("s", "cli-1", "/w", "hi", null, List.of(), false, null,
                "You are careful.");
        assertThat(runner.stdin(resumed, "cli-1")).isEqualTo("hi");
    }

    /** The account login is the credential: nothing is handed to the process, whatever the run was given. */
    @Test
    void noEnvironmentEvenWithARunCredential() {
        AgentRunRequest request = new AgentRunRequest("s", null, "/w", "hi", null, List.of(), true, null,
                null, List.of(), null,
                new com.superagent.core.chat.RunCredential("id", "https://x/", "sk-secret", false),
                null, null, null, false);
        assertThat(runner.environment(request)).isEmpty();
    }

    /**
     * The captured stream of {@code doubao -p "回复一个字：好" --output-format stream-json} (Doubao CLI 2.42.1):
     * Claude Code's shape — system/init, a stream_event text delta, the assistant message, the result. The parser
     * must read all four and end on the result; usage stays empty because the CLI reports none.
     */
    @Test
    void parserReadsTheCapturedDoubaoStream() {
        JsonLineCliRunner.LineParser parser = runner.newParser();
        List<JsonLineCliRunner.Line> events = new ArrayList<>();
        for (String line : List.of(
                "{\"type\":\"system\",\"subtype\":\"init\",\"session_id\":\"38462510199441666\"}",
                "{\"type\":\"stream_event\",\"session_id\":\"38462510199441666\",\"message_id\":\"65220507822395650\","
                        + "\"event\":{\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":\"好\"}}}",
                "{\"type\":\"assistant\",\"session_id\":\"38462510199441666\",\"message\":{\"id\":\"65220507822395650\","
                        + "\"role\":\"assistant\",\"content\":[{\"type\":\"text\",\"text\":\"好\"}]}}",
                "{\"type\":\"result\",\"subtype\":\"success\",\"is_error\":false,\"session_id\":\"38462510199441666\","
                        + "\"result\":{\"type\":\"text\",\"content\":\"好\"},\"message_id\":\"65220507822395650\","
                        + "\"tool_calls_truncated\":false}")) {
            events.addAll(parser.parse(line));
        }
        assertThat(events).extracting(JsonLineCliRunner.Line::type)
                .containsExactly(AgentEventType.SYSTEM, AgentEventType.TEXT, AgentEventType.RESULT);
        // the assistant snapshot line stays quiet: its text already streamed as a delta
        assertThat(parser.tokens("seed-2-2-preview")).isEmpty();
    }
}
