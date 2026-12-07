package com.superagent.runtime.cli;

import com.superagent.core.process.Collect;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class CodexRolloutsTest {

    private static final String THREAD = "0199a1b2-c3d4";

    /** From the lines its machine brought back: the last request's context, and the compactions of this run only. */
    @Test
    void theLastRequestsContextAndThisRunsCompactionsComeFromTheThreadsRollout() {
        Instant start = Instant.parse("2026-12-06T10:00:00Z");
        List<Collect.Collected> found = List.of(
                new Collect.Collected("sessions/2026/12/06/rollout-2026-12-06T09-00-00-" + THREAD + ".jsonl", List.of(
                        "{\"timestamp\":\"2026-12-06T09:30:00Z\",\"type\":\"compacted\",\"payload\":{}}",
                        "{\"timestamp\":\"2026-12-06T10:01:00Z\",\"type\":\"compacted\",\"payload\":{}}",
                        "{\"timestamp\":\"2026-12-06T10:02:00Z\",\"type\":\"event_msg\",\"payload\":{\"type\":\"token_count\","
                                + "\"info\":{\"last_token_usage\":{\"input_tokens\":81234},\"total_token_usage\":{\"input_tokens\":900000}}}}")),
                new Collect.Collected("sessions/2026/12/06/rollout-2026-12-06T09-00-00-another.jsonl", List.of(
                        "{\"timestamp\":\"2026-12-06T10:03:00Z\",\"type\":\"compacted\",\"payload\":{}}")));

        assertThat(CodexRollouts.lastRequestInput(found, THREAD)).contains(81234L);
        assertThat(CodexRollouts.compactionsSince(found, THREAD, start)).as("one before the run, one in another thread")
                .isEqualTo(1);
        assertThat(CodexRollouts.lastRequestInput(found, "unknown")).isEmpty();
        assertThat(CodexRollouts.lastRequestInput(List.of(), THREAD)).as("nothing brought back: unknown, as before").isEmpty();
    }
}
