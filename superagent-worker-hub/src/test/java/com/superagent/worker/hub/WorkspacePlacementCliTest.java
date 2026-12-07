package com.superagent.worker.hub;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** A Worker reports the programs it has; a run asks for its runner: Qoder runs qoderclicn, DeepSeek dsh, GLM claude. */
class WorkspacePlacementCliTest {

    @Test
    void aRunnersNameFindsTheProgramTheWorkerReported() throws Exception {
        JsonNode clis = new ObjectMapper().readTree("[\"claude\", \"qoderclicn\", \"dsh\", \"git\"]");
        assertThat(WorkspacePlacement.has(clis, "qoder")).isTrue();
        assertThat(WorkspacePlacement.has(clis, "deepseek")).isTrue();
        assertThat(WorkspacePlacement.has(clis, "glm")).isTrue(); // GLM runs on Claude Code
        assertThat(WorkspacePlacement.has(clis, "claude")).isTrue();
        assertThat(WorkspacePlacement.has(clis, "git")).isTrue();
        assertThat(WorkspacePlacement.has(clis, "codex")).isFalse();
        assertThat(WorkspacePlacement.has(clis, "minimax")).isFalse(); // mcode isn't there
    }
}
