package com.superagent.runtime.cli;

import com.superagent.core.chat.AgentEventType;
import com.superagent.core.chat.AgentRunRequest;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Verifies the Doubao wire mapping against streams captured from the CLI (2.42.1) — {@code doubao -p … --output-format
 * stream-json} — kept verbatim in test resources {@code doubao/}.
 */
class DoubaoCliAgentRunnerTest {

    /** What a task's working turn is granted. */
    private static final List<String> WORKING = List.of("Read", "Glob", "Grep", "Edit", "Write", "Bash");
    private static final List<String> READ_ONLY = List.of("Read", "Grep", "Glob");

    private final DoubaoCliAgentRunner runner = new DoubaoCliAgentRunner("doubao", 600);

    /** A working turn: the task's workspace is named for Doubao's own tools, the prompt is on stdin, all is allowed. */
    @Test
    void aWorkingTurnNamesItsWorkspaceAndRunsHeadless() throws Exception {
        AgentRunRequest request = new AgentRunRequest("s", null, "/w", "do it", "seed-2-2-preview",
                WORKING, false, null, null);
        assertThat(runner.buildCommand(request, null, new ArrayList<>())).containsExactly("doubao",
                "-C", Path.of("/w").toString(),
                "-p", "-", "--output-format", "stream-json",
                "--permission-mode", "always_allow", "--model", "seed-2-2-preview");
    }

    /** A resumed run goes on in the same workspace, on the CLI's own session id, with no model of its own. */
    @Test
    void aResumedRunStaysInItsWorkspace() throws Exception {
        AgentRunRequest request = new AgentRunRequest("s", "38462510199441666", "/w", "go on", null,
                WORKING, false, null, null);
        assertThat(runner.buildCommand(request, "38462510199441666", new ArrayList<>()))
                .contains("doubao", "-C", Path.of("/w").toString(), "-p", "-", "--resume", "38462510199441666")
                .doesNotContain("--model", "--effort");
    }

    @Test
    void theEffortATurnAsksForIsPassedOn() throws Exception {
        AgentRunRequest request = new AgentRunRequest("s", null, "/w", "hi", null, WORKING, false, null, null,
                List.of(), null, null, "xhigh");
        assertThat(runner.buildCommand(request, null, new ArrayList<>())).containsSubsequence("--effort", "xhigh");
    }

    /**
     * Doubao has no allowlist: a read-only turn, and one granted nothing, get {@code ask_risky} (its own Write and
     * Edit are then dropped in headless mode; reads and shell commands still run, so it is not read-only); a working
     * turn and the full pass get {@code always_allow}, the only mode in which headless work gets done.
     */
    @Test
    void aReadOnlyTurnAsksBeforeRiskyToolsAndSoDoesOneGrantedNothing() {
        assertThat(DoubaoCliAgentRunner.permissionMode(request(READ_ONLY, false))).isEqualTo("ask_risky");
        assertThat(DoubaoCliAgentRunner.permissionMode(request(List.of(), false))).isEqualTo("ask_risky");
        assertThat(DoubaoCliAgentRunner.permissionMode(request(WORKING, false))).isEqualTo("always_allow");
        assertThat(DoubaoCliAgentRunner.permissionMode(request(List.of("Bash(git:*)"), false))).isEqualTo("always_allow");
        assertThat(DoubaoCliAgentRunner.permissionMode(request(List.of(), true))).isEqualTo("always_allow");
    }

    /** Doubao has no system-prompt flag: a fresh session carries it atop the turn; a resumed one is just the turn. */
    @Test
    void systemPromptRidesTheFirstTurn() {
        AgentRunRequest fresh = new AgentRunRequest("s", null, "/w", "hi", null, WORKING, false, null,
                "You are careful.");
        assertThat(runner.stdin(fresh, null)).isEqualTo("You are careful.\n\nhi");
        AgentRunRequest resumed = new AgentRunRequest("s", "cli-1", "/w", "hi", null, WORKING, false, null,
                "You are careful.");
        assertThat(runner.stdin(resumed, "cli-1")).isEqualTo("hi");
    }

    /** The account login is the credential: nothing is handed to the process, whatever the run was given. */
    @Test
    void noEnvironmentEvenWithARunCredential() {
        AgentRunRequest request = new AgentRunRequest("s", null, "/w", "hi", null, WORKING, true, null,
                null, List.of(), null,
                new com.superagent.core.chat.RunCredential("id", "https://x/", "sk-secret", false),
                null, null, null, false);
        assertThat(runner.environment(request)).isEmpty();
        assertThat(runner.precondition(request)).isNull(); // no key to demand
    }

    /** The captured answer to "回复一个字：好": the session id, the streamed text, and the same text as the result. */
    @Test
    void readsACapturedTextOnlyStream() throws Exception {
        List<JsonLineCliRunner.Line> events = replay("stream-text.jsonl");
        assertThat(events).extracting(JsonLineCliRunner.Line::type)
                .containsExactly(AgentEventType.SYSTEM, AgentEventType.TEXT, AgentEventType.RESULT);
        assertThat(events.get(0).payload()).isEqualTo("38462510199441666"); // the CLI's session id, for --resume
        assertThat(events.get(1).payload()).isEqualTo("好");
        // Doubao's result is an object; read as Claude Code's text it came out empty, and the turn had no result.
        assertThat(events.get(2).payload()).isEqualTo("好");
        assertThat(runner.newParser().tokens("seed-2-2-preview")).isEmpty();
    }

    /**
     * The captured run of a tool call ({@code echo hi > t4.txt}): the call arrives only as a whole assistant
     * message, so without the runner's own reading of it the platform would see the result and never the call.
     */
    @Test
    void showsTheToolCallItsResultAndTheFinalText() throws Exception {
        List<JsonLineCliRunner.Line> events = replay("stream-tool-call.jsonl");
        assertThat(events).extracting(JsonLineCliRunner.Line::type).containsExactly(
                AgentEventType.SYSTEM, AgentEventType.TOOL_USE, AgentEventType.TOOL_RESULT,
                AgentEventType.TEXT, AgentEventType.RESULT);
        assertThat(events.get(1).payload()).isEqualTo("Bash");
        assertThat(events.get(2).payload()).startsWith("Command 'echo hi > t4.txt' exited with code 0.");
        assertThat(events.get(3).payload()).isEqualTo("done");
        assertThat(events.get(4).payload()).isEqualTo("done");
    }

    /** A bad argument ends the run as an error in the CLI's own words (it keeps them in {@code errors[]}). */
    @Test
    void anArgumentErrorIsReportedInTheCLIsWords() throws Exception {
        List<JsonLineCliRunner.Line> events = replay("result-invalid-arguments.jsonl");
        assertThat(events).singleElement().satisfies(e -> {
            assertThat(e.type()).isEqualTo(AgentEventType.ERROR);
            assertThat(e.payload()).isEqualTo("无法识别参数 a，请使用 doubao --help 查看用法。");
        });
    }

    /** The CLI's own log lines share stdout with the stream. */
    @Test
    void theCLIsOwnLogLinesOnStdoutAreIgnored() {
        assertThat(runner.newParser().parse(
                "[cli-chat] {\"level\":\"info\",\"eventName\":\"cli_task_started\",\"meta\":{\"request_id\":\"r\"}}"))
                .isEmpty();
    }

    private static AgentRunRequest request(List<String> tools, boolean skipPermissions) {
        return new AgentRunRequest("s", null, "/w", "hi", null, tools, skipPermissions, null, null);
    }

    private List<JsonLineCliRunner.Line> replay(String resource) throws IOException {
        JsonLineCliRunner.LineParser parser = runner.newParser();
        List<JsonLineCliRunner.Line> events = new ArrayList<>();
        for (String line : captured(resource)) {
            events.addAll(parser.parse(line));
        }
        return events;
    }

    private static List<String> captured(String name) throws IOException {
        try (InputStream in = DoubaoCliAgentRunnerTest.class.getResourceAsStream("/doubao/" + name)) {
            assertThat(in).as("test resource doubao/" + name).isNotNull();
            return new String(in.readAllBytes(), StandardCharsets.UTF_8).lines()
                    .filter(l -> !l.isBlank()).toList();
        }
    }
}
