package com.superagent.runtime.cli;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * The part of a lean Codex run that is settled on the machine running it, once its CODEX_HOME and staged files are
 * known there: the text-only instructions file, and the MCP servers in that machine's own Codex config turned off.
 * Apart from {@link CodexCliAgentRunner}, which only says what the run needs and never reads a machine's disk.
 */
public final class CodexLeanProcess {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Pattern SERVER_NAME = Pattern.compile("[A-Za-z0-9_-]{1,64}");

    private CodexLeanProcess() {
    }

    /** Runs on the execution machine, after its CODEX_HOME and staged-file placeholders are resolved. */
    public static void configureLeanProcess(ProcessBuilder process) {
        if (!"1".equals(process.environment().remove("SUPERAGENT_CODEX_LEAN"))) return;
        String instructions = process.environment().remove("SUPERAGENT_CODEX_TEXT_INSTRUCTIONS");
        if (instructions != null) {
            // Quote after resolving ${run}, so Windows backslashes cannot become TOML escape sequences.
            for (int i = 0; i < process.command().size(); i++) {
                if (process.command().get(i).startsWith("model_instructions_file=")) {
                    process.command().set(i, "model_instructions_file=" + jsonString(instructions));
                }
            }
        }
        String home = process.environment().get("CODEX_HOME");
        if (home == null || home.isBlank()) {
            String user = process.environment().getOrDefault("HOME",
                    process.environment().getOrDefault("USERPROFILE", System.getProperty("user.home")));
            home = Path.of(user, ".codex").toString();
        }
        Set<String> supplied = new java.util.HashSet<>();
        Pattern explicit = Pattern.compile("mcp_servers\\.([A-Za-z0-9_-]+)\\.url=.*");
        for (String arg : process.command()) {
            var match = explicit.matcher(arg);
            if (match.matches()) supplied.add(match.group(1));
        }
        disableHostMcp(process.command(), Path.of(home), supplied);
    }

    static void disableHostMcp(List<String> cmd, Path home, Set<String> supplied) {
        if (home == null || !Files.isRegularFile(home.resolve("config.toml"))) return;
        Pattern table = Pattern.compile("^\\s*\\[\\s*mcp_servers\\.(\"(?:[^\"\\\\]|\\\\.)*\"|'[^']*'|[A-Za-z0-9_-]+)\\s*[.\\]]");
        Set<String> disabled = new java.util.HashSet<>();
        try {
            for (String line : Files.readAllLines(home.resolve("config.toml"), StandardCharsets.UTF_8)) {
                var match = table.matcher(line);
                if (!match.find()) continue;
                String key = match.group(1);
                String name = key.startsWith("\"") ? JSON.readTree(key).asText()
                        : key.startsWith("'") ? key.substring(1, key.length() - 1) : key;
                // Codex splits -c paths on dots without TOML-unquoting the components. Quoting even a
                // simple name creates a NEW server named \"name\" with no transport and breaks startup.
                // Leave unusual names untouched rather than generating an ambiguous override path.
                if (SERVER_NAME.matcher(name).matches() && !supplied.contains(name) && disabled.add(name)) {
                    cmd.add("-c");
                    cmd.add("mcp_servers." + name + ".enabled=false");
                }
            }
        } catch (IOException e) {
            throw new java.io.UncheckedIOException("Cannot read chat MCP configuration", e);
        }
    }

    private static String jsonString(String value) {
        try {
            return JSON.writeValueAsString(value);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }
}
