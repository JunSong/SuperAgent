package com.superagent.runtime.cli;

import com.superagent.core.chat.AgentRunRequest;
import com.superagent.core.chat.ReasoningEffort;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** A chat's reasoning level reaches the CLIs that take one, in their own flag; others are never offered it. */
class ReasoningEffortTest {

    private static final AgentRunRequest RUN = new AgentRunRequest("s1", null, "/w", "hi", "m", List.of(), false, null, null);

    @Test
    void eachCliGetsTheLevelInItsOwnFlag() {
        assertThat(new ClaudeCliAgentRunner("claude", 600).buildCommand(RUN.withEffort("xhigh"), null))
                .containsSubsequence("--effort", "xhigh");
        assertThat(new CodexCliAgentRunner("codex", 600).buildCommand(RUN.withEffort("high"), null))
                .containsSubsequence("-c", "model_reasoning_effort=\"high\"");
        assertThat(new ClaudeCliAgentRunner("claude", 600).buildCommand(RUN, null)).doesNotContain("--effort");
    }

    @Test
    void onlyLevelsTheCliTakesAreAccepted() {
        assertThat(ReasoningEffort.check("claude", "MAX")).isEqualTo("max");
        assertThat(ReasoningEffort.check("codex", " ")).isNull();
        assertThatThrownBy(() -> ReasoningEffort.check("codex", "max")).hasMessageContaining("low / medium / high / xhigh");
        assertThatThrownBy(() -> ReasoningEffort.check("kimi", "high")).hasMessageContaining("不支持");
        assertThat(ReasoningEffort.levels("deepseek")).isEmpty();
        assertThat(ReasoningEffort.accepts("claude", null)).isFalse(); // no level chosen: the usual case, never an error
        assertThat(ReasoningEffort.accepts("claude", "high")).isTrue();
    }
}
