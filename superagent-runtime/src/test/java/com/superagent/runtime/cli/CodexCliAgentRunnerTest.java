package com.superagent.runtime.cli;

import com.superagent.core.chat.AgentEventType;
import com.superagent.core.chat.AgentRunRequest;
import com.superagent.core.chat.Cancellation;
import com.superagent.core.chat.ImageAttachment;
import com.superagent.core.chat.RunCredential;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** Verifies the Codex wire mapping against lines captured from {@code codex exec --json}. */
class CodexCliAgentRunnerTest {

    @Test
    void compactChatKeepsLoginAndScopedMcpWithoutTaskTooling(@TempDir Path home) throws Exception {
        var runner = new CodexCliAgentRunner("codex", 600);
        var chat = new AgentRunRequest("s", null, "/w", "hi", "model",
                List.of("mcp__superagent__internal"), false,
                "{\"mcpServers\":{\"superagent\":{\"url\":\"http://localhost/mcp\"}}}", null);
        Files.writeString(home.resolve("config.toml"), "[mcp_servers.host]\ncommand='host'\n"
                + "[mcp_servers.\"superagent\"]\nurl='http://old'\n[mcp_servers.'other-server'.env]\nX='y'\n");
        var cmd = runner.buildCommand(chat, null);
        CodexCliAgentRunner.disableHostMcp(cmd, home, chat);
        assertThat(cmd).contains("features.multi_agent=false", "features.plugins=false",
                "features.browser_use=false", "skills.include_instructions=false", "features.shell_tool=false",
                "mcp_servers.host.enabled=false", "mcp_servers.other-server.enabled=false")
                .doesNotContain("--ignore-user-config", "--ignore-rules", "mcp_servers.superagent.enabled=false");
        var task = new AgentRunRequest("task", null, "/w", "work", "model", List.of("Bash"), false, null, null);
        assertThat(runner.buildCommand(task, null)).doesNotContain("features.shell_tool=false",
                "features.plugins=false", "skills.include_instructions=false");
    }

    @Test
    void hostMcpOverridesParseInInstalledCodex(@TempDir Path home) throws Exception {
        String cli = installedCodex();
        org.junit.jupiter.api.Assumptions.assumeTrue(cli != null, "Codex CLI is optional in CI");
        Files.writeString(home.resolve("config.toml"), "[mcp_servers.\"node_repl\"]\ncommand='unused'\n"
                + "[mcp_servers.'other-server']\nurl='http://localhost/mcp'\n");
        var request = new AgentRunRequest("s", null, home.toString(), "hi", null,
                List.of("mcp__superagent__internal"), false, null, null);
        var cmd = new java.util.ArrayList<String>(List.of(cli));
        CodexCliAgentRunner.disableHostMcp(cmd, home, request);
        cmd.addAll(List.of("mcp", "get", "node_repl", "--json"));
        var builder = new ProcessBuilder(cmd).redirectErrorStream(true);
        builder.environment().put("CODEX_HOME", home.toString());
        var process = builder.start();
        try {
            assertThat(process.waitFor(15, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            String output = new String(process.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            assertThat(process.exitValue()).as(output).isZero();
            assertThat(output).contains("\"enabled\": false", "\"command\": \"unused\"");
        } finally {
            process.destroyForcibly();
        }
    }

    private static String installedCodex() {
        // Match CliPaths: prefer the server's managed install over an older global PATH version.
        for (Path root : List.of(Path.of(".."), Path.of("."))) {
            Path managed = root.resolve("superagent-server/data/runtime/node/current/bin/codex").toAbsolutePath().normalize();
            if (Files.isExecutable(managed)) return managed.toString();
        }
        return java.util.Arrays.stream(System.getenv().getOrDefault("PATH", "").split(java.io.File.pathSeparator))
                .map(p -> Path.of(p, "codex")).filter(Files::isExecutable).map(Path::toString).findFirst().orElse(null);
    }

    @Test
    void installedCodexRendersChatWithoutCollaborationSleepOrResearchTools(@TempDir Path home) throws Exception {
        assertLeanPrompt(home, false);
    }

    @Test
    void installedCodexRendersBackgroundTextWithoutHostSkillsOrAgentTools(@TempDir Path home) throws Exception {
        assertLeanPrompt(home, true);
    }

    private void assertLeanPrompt(Path home, boolean textOnly) throws Exception {
        String cli = installedCodex();
        org.junit.jupiter.api.Assumptions.assumeTrue(cli != null, "Codex CLI is optional in CI");
        var help = new ProcessBuilder(cli, "debug", "--help").redirectErrorStream(true).start();
        assertThat(help.waitFor(15, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
        String supported = new String(help.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        org.junit.jupiter.api.Assumptions.assumeTrue(supported.contains("prompt-input"), "Requires prompt-input debug support");
        var request = new AgentRunRequest("s", null, home.toString(), "hi", null,
                List.of("mcp__superagent__internal"), false, null, null);
        if (textOnly) request = request.asTextOnly();
        Path instructions = null;
        if (textOnly) { // what the machine running it stages as ${run}/text-instructions.txt
            instructions = home.resolve("text-instructions.txt");
            Files.writeString(instructions, CodexCliAgentRunner.TEXT_INSTRUCTIONS);
        }
        Files.writeString(home.resolve("config.toml"), "developer_instructions='KEEP_BACKGROUND_POLICY_MARKER'\n");
        var rendered = new java.util.ArrayList<String>(List.of(cli));
        List<String> run = new CodexCliAgentRunner(cli, 30).buildCommand(request, null, instructions);
        // Use the exact generated config overrides, but render locally instead of sending an inference request.
        for (int i = 0; i < run.size() - 1; i++) {
            if (run.get(i).equals("-c")) rendered.addAll(List.of("-c", run.get(++i)));
        }
        rendered.addAll(List.of("debug", "prompt-input", "hi"));
        // stdout is the JSON; a warning the CLI prints (on stderr) mustn't land in it.
        var builder = new ProcessBuilder(rendered).directory(home.toFile());
        builder.environment().put("CODEX_HOME", home.toString());
        var process = builder.start();
        // Consume while running: tool definitions can exceed the pipe buffer.
        var output = new java.io.ByteArrayOutputStream();
        var errors = new java.io.ByteArrayOutputStream();
        Thread reader = Thread.ofPlatform().start(() -> {
            try { process.getInputStream().transferTo(output); }
            catch (java.io.IOException e) { throw new java.io.UncheckedIOException(e); }
        });
        Thread errReader = Thread.ofPlatform().start(() -> {
            try { process.getErrorStream().transferTo(errors); }
            catch (java.io.IOException e) { throw new java.io.UncheckedIOException(e); }
        });
        try {
            assertThat(process.waitFor(15, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            reader.join(2000);
            errReader.join(2000);
            String text = output.toString(java.nio.charset.StandardCharsets.UTF_8);
            assertThat(process.exitValue()).as(errors.toString(java.nio.charset.StandardCharsets.UTF_8)).isZero();
            var input = new com.fasterxml.jackson.databind.ObjectMapper().readTree(text);
            var names = new java.util.ArrayList<String>();
            for (var item : input) for (var tool : item.path("tools")) names.add(tool.path("name").asText());
            assertThat(names).doesNotContain("collaboration", "clock");
            assertThat(text).doesNotContain("### `web__run`", "### `create_goal`", "### `view_image`");
            assertThat(text).contains("KEEP_BACKGROUND_POLICY_MARKER");
            if (textOnly) {
                assertThat(text).contains("You transform supplied text.")
                        .doesNotContain("You are Codex, an agent", "<environment_context>");
            }
        } finally {
            process.destroyForcibly();
            if (instructions != null) Files.deleteIfExists(instructions);
        }
    }

    private static List<AgentEventType> types(List<CodexStreamParser.ParsedEvent> events) {
        return events.stream().map(CodexStreamParser.ParsedEvent::type).toList();
    }

    @Test
    void completedTurnDoesNotWaitForTheCliToExit(@TempDir Path dir) throws Exception {
        Path fake = dir.resolve("fake-codex");
        Files.writeString(fake, "#!/bin/sh\ncat >/dev/null\nprintf '%s\\n' '{\"type\":\"item.completed\",\"item\":{\"type\":\"agent_message\",\"text\":\"done\"}}' '{\"type\":\"turn.completed\",\"usage\":{\"input_tokens\":10,\"output_tokens\":2}}'\nsleep 8\n");
        fake.toFile().setExecutable(true);
        var events = new java.util.concurrent.CopyOnWriteArrayList<com.superagent.core.chat.AgentEvent>();
        long start = System.nanoTime();
        new CodexCliAgentRunner(fake.toString(), 30).run(
                new AgentRunRequest("s1", null, dir.toString(), "hello", "test-model", List.of(), false, null, null),
                events::add, new Cancellation());
        assertThat(java.time.Duration.ofNanos(System.nanoTime() - start)).isLessThan(java.time.Duration.ofSeconds(4));
        assertThat(events).extracting(com.superagent.core.chat.AgentEvent::type).contains(AgentEventType.RESULT, AgentEventType.TOKENS);
        assertThat(events).extracting(com.superagent.core.chat.AgentEvent::type).doesNotContain(AgentEventType.ERROR);
    }

    @Test
    void parsesATurnIntoThreadIdTextAndResult() {
        CodexStreamParser p = new CodexStreamParser();
        assertThat(p.parse("{\"type\":\"thread.started\",\"thread_id\":\"01a1-t\"}"))
                .containsExactly(new CodexStreamParser.ParsedEvent(AgentEventType.SYSTEM, "01a1-t"));
        // configuration warnings arrive as error items; they are not failures
        assertThat(p.parse("{\"type\":\"item.completed\",\"item\":{\"id\":\"i0\",\"type\":\"error\",\"message\":\"ignoring 1 setting\"}}")).isEmpty();
        assertThat(types(p.parse("{\"type\":\"item.started\",\"item\":{\"id\":\"i1\",\"type\":\"command_execution\",\"command\":\"ls\"}}")))
                .containsExactly(AgentEventType.TOOL_USE);
        assertThat(p.parse("{\"type\":\"item.completed\",\"item\":{\"id\":\"i1\",\"type\":\"command_execution\",\"command\":\"ls\"}}"))
                .isEmpty(); // already announced on start
        assertThat(p.parse("{\"type\":\"item.completed\",\"item\":{\"id\":\"i2\",\"type\":\"agent_message\",\"text\":\"蓝鲸42\"}}"))
                .containsExactly(new CodexStreamParser.ParsedEvent(AgentEventType.TEXT, "蓝鲸42"));
        assertThat(p.parse("{\"type\":\"turn.completed\",\"usage\":{\"input_tokens\":20187,\"output_tokens\":5}}"))
                .containsExactly(new CodexStreamParser.ParsedEvent(AgentEventType.RESULT, "蓝鲸42"));
        assertThat(p.threadId()).isEqualTo("01a1-t");
        assertThat(p.finished()).isTrue();

        assertThat(types(new CodexStreamParser().parse("{\"type\":\"turn.failed\",\"error\":{\"message\":\"quota\"}}")))
                .containsExactly(AgentEventType.ERROR);
    }

    @Test
    void passesHttpMcpServersAsConfigOverridesWithTheTokenKeptOutOfArgv() {
        CodexCliAgentRunner runner = new CodexCliAgentRunner("codex", 600);
        String mcp = "{\"mcpServers\":{\"superagent\":{\"type\":\"http\",\"url\":\"http://127.0.0.1:8080/mcp\","
                + "\"headers\":{\"Authorization\":\"Bearer s3cret\"}}}}";
        AgentRunRequest req = new AgentRunRequest("s1", null, "/w", "hi", null, List.of(), false, mcp, null);

        List<String> cmd = runner.buildCommand(req, null);
        assertThat(cmd).containsSubsequence("-c", "mcp_servers.superagent.url=\"http://127.0.0.1:8080/mcp\"",
                "-c", "mcp_servers.superagent.default_tools_approval_mode=\"approve\"",
                "-c", "mcp_servers.superagent.bearer_token_env_var=\"SUPERAGENT_MCP_TOKEN_SUPERAGENT\"");
        assertThat(String.join(" ", cmd)).doesNotContain("s3cret");
        assertThat(CodexCliAgentRunner.mcpServers(req)).singleElement()
                .satisfies(s -> assertThat(s.token()).isEqualTo("s3cret"));
    }

    @Test
    void aPoolCredentialPointsTheRunAtItsEndpointWithTheKeyOutOfArgv() {
        CodexCliAgentRunner runner = new CodexCliAgentRunner("codex", 600);
        AgentRunRequest req = new AgentRunRequest("s1", null, "/w", "hi", null, List.of(), false, null, null)
                .withCredential(new RunCredential("c1", "https://relay.example/v1", "sk-relay-key", false));
        List<String> cmd = runner.buildCommand(req, null);
        // A provider of the run's own, with the WebSocket transport off: gateways that don't take it answer 405.
        assertThat(cmd).containsSubsequence("-c", "model_provider=\"superagent\"",
                "-c", "model_providers.superagent.base_url=\"https://relay.example/v1\"",
                "-c", "model_providers.superagent.env_key=\"OPENAI_API_KEY\"",
                "-c", "model_providers.superagent.supports_websockets=false");
        assertThat(String.join(" ", cmd)).doesNotContain("sk-relay-key");
    }

    @Test
    void buildsNewAndResumeCommandsWithModelAndSandbox() {
        CodexCliAgentRunner runner = new CodexCliAgentRunner("codex", 600);
        AgentRunRequest first = new AgentRunRequest("s1", null, "/w", "-rm everything", "gpt-6-sol",
                List.of("Read", "Edit"), false, null, null);
        assertThat(runner.buildCommand(first, null)).containsExactly(
                "codex", "exec", "--json", "--skip-git-repo-check", "-s", "workspace-write", "-m", "gpt-6-sol", "-");

        AgentRunRequest resume = new AgentRunRequest("s1", "s1", "/w", "again", null, List.of(), false, null, null);
        assertThat(runner.buildCommand(resume, "01a1-t")).containsExactly(
                "codex", "exec", "--json", "--skip-git-repo-check", "-s", "read-only", "resume", "01a1-t", "-");

        // One "--image=" per image: a bare "-i" takes several values and would swallow the "-" stdin marker.
        AgentRunRequest withImage = new AgentRunRequest("s1", "s1", "/w", "look", null, List.of(), false, null, null,
                List.of(new ImageAttachment("/data/a/0.png", "image/png")));
        assertThat(runner.buildCommand(withImage, "01a1-t")).containsExactly(
                "codex", "exec", "--json", "--skip-git-repo-check", "-s", "read-only", "resume",
                "--image=/data/a/0.png", "01a1-t", "-");
    }

    @Test
    void aTamperedThreadIdFileNeverReachesArgv(@TempDir Path dir) throws Exception {
        Path f = dir.resolve(".superagent/codex-sessions/s1");
        Files.createDirectories(f.getParent());
        // What a prompt-injected agent with workspace-write could plant to disable the sandbox on resume.
        Files.writeString(f, "--dangerously-bypass-approvals-and-sandbox");
        Path log = dir.resolve("argv.log");
        Path fake = dir.resolve("codex");
        Files.writeString(fake, "#!/bin/sh\necho \"$*\" > '" + log + "'\ncat > /dev/null\n");
        fake.toFile().setExecutable(true);

        new CodexCliAgentRunner(fake.toString(), 30).run(
                new AgentRunRequest("s1", "s1", dir.toString(), "go on", null, List.of(), false, null, null),
                e -> { }, new Cancellation());

        String argv = Files.readString(log);
        assertThat(argv).doesNotContain("dangerously").doesNotContain("resume").contains("-s read-only");
    }
}
