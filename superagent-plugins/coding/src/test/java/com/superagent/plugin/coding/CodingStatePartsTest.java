package com.superagent.plugin.coding;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** Per-file diffs are stored beside the flow state, not inside the JSON the task page loads on every poll. */
class CodingStatePartsTest {

    @Test
    void perFileDiffsStayOutOfTheStateJson() {
        CodingState state = new CodingState();
        state.patches.put("a.txt", "diff --git a/a.txt b/a.txt\n+hello");

        assertThat(state.toJson()).doesNotContain("diff --git");
        assertThat(CodingState.fromJson(state.toJson()).patches).isEmpty();
    }
}
