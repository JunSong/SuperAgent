package com.superagent.runtime.cli;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.superagent.core.process.Collect;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Optional;

/**
 * What a Codex run's rollout ({@code <CODEX_HOME>/sessions/YYYY/MM/DD/rollout-…-<thread>.jsonl}) tells that its
 * {@code exec --json} stream doesn't: the context its last request read, whether it compacted the thread, and the model
 * it ran on (when none was asked for: the CLI's own default, on an employee's own sign-in). The
 * rollout is on the machine that ran it: that machine brings back the lines asked for here when the run ends
 * ({@link Collect}), so the control plane never reads its disk.
 */
final class CodexRollouts {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String GLOB = "sessions/**/rollout-*.jsonl";

    /** The last per-request figure, and the compactions (a thread compacts rarely: the last few are enough). */
    static final List<Collect> COLLECT = List.of(
            new Collect("CODEX_HOME", ".codex", GLOB, "\"type\":\"token_count\"", 1),
            new Collect("CODEX_HOME", ".codex", GLOB, "\"type\":\"compacted\"", 20),
            new Collect("CODEX_HOME", ".codex", GLOB, "\"type\":\"turn_context\"", 1));

    private CodexRollouts() {
    }

    /** The context the thread's last request read, cached part included ({@code last_token_usage}); empty when unknown. */
    static Optional<Long> lastRequestInput(List<Collect.Collected> found, String thread) {
        Long input = null;
        for (String line : linesOf(found, thread)) {
            if (!line.contains("\"token_count\"")) {
                continue;
            }
            JsonNode last = tree(line).path("payload").path("info").path("last_token_usage");
            if (last.path("input_tokens").canConvertToLong()) {
                input = Math.max(0, last.path("input_tokens").asLong());
            }
        }
        return Optional.ofNullable(input);
    }

    /** The model the thread's last turn ran on ({@code turn_context.payload.model}); empty when unknown. */
    static Optional<String> model(List<Collect.Collected> found, String thread) {
        String model = null;
        for (String line : linesOf(found, thread)) {
            if (line.contains("\"turn_context\"")) {
                String m = tree(line).path("payload").path("model").asText("").strip();
                if (!m.isEmpty()) {
                    model = m;
                }
            }
        }
        return Optional.ofNullable(model);
    }

    /** How many times the thread was compacted since {@code since} (the run's start): its rollout logs each. */
    static int compactionsSince(List<Collect.Collected> found, String thread, Instant since) {
        int n = 0;
        for (String line : linesOf(found, thread)) {
            if (line.contains("\"type\":\"compacted\"") && !at(tree(line)).isBefore(since)) {
                n++;
            }
        }
        return n;
    }

    private static List<String> linesOf(List<Collect.Collected> found, String thread) {
        if (thread == null) {
            return List.of();
        }
        String suffix = "-" + thread + ".jsonl";
        return found.stream().filter(c -> c.file().endsWith(suffix)).flatMap(c -> c.lines().stream()).toList();
    }

    private static Instant at(JsonNode line) {
        try {
            return Instant.parse(line.path("timestamp").asText(""));
        } catch (DateTimeParseException e) {
            return Instant.EPOCH; // undated: not counted as this run's
        }
    }

    private static JsonNode tree(String line) {
        try {
            return JSON.readTree(line);
        } catch (java.io.IOException e) {
            return JSON.missingNode();
        }
    }
}
