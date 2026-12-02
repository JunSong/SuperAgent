package com.superagent.worktypes;

import org.junit.jupiter.api.Test;


import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** A work type's text: a mistake says what to fix, and only the checks and reviewers plugins register are taken. */
class WorkTypesTest {

    /** What the installed plugins register, as far as these tests need. */
    private static final WorkTypes.Known KNOWN = new WorkTypes.Known(java.util.Set.of("links", "evidence_ids"), java.util.Set.of("editor"));

    private static WorkType parse(String content) {
        return WorkTypes.parse("id", "测试", null, "personal", false, true, true, content, KNOWN);
    }

    @Test
    void theNewFieldsAreCheckedToo() {
        String step = "---\nworktype: x\nsteps:\n  - key: a\n    name: 甲\n    do: work\n    %s\n---\n";
        assertThatThrownBy(() -> parse(step.formatted("checks: [links]"))).hasMessageContaining("do: write");
        assertThatThrownBy(() -> parse(step.formatted("reviewers: [editor]"))).hasMessageContaining("do: review");
        assertThatThrownBy(() -> parse("---\nworktype: x\nsteps:\n  - key: w\n    name: 写\n    do: write\n    checks: [spelling]\n---\n"))
                .hasMessageContaining("spelling");
        assertThatThrownBy(() -> parse("---\nworktype: x\nsteps:\n  - key: w\n    name: 写\n    do: write\n    checks: [evidence_ids]\n---\n"))
                .hasMessageContaining("evidence: true");
        assertThatThrownBy(() -> parse("---\nworktype: x\nrepo: sometimes\nsteps:\n  - key: a\n    name: 甲\n    do: work\n---\n"))
                .hasMessageContaining("repo");
    }

    @Test
    void mistakesSayWhatToFixAndADeliverStepIsAddedWhenMissing() {
        assertThatThrownBy(() -> parse("## 只有说明")).hasMessageContaining("---");
        assertThatThrownBy(() -> parse("---\nworktype: x\n---\n")).hasMessageContaining("steps");
        assertThatThrownBy(() -> parse("---\nworktype: x\nsteps:\n  - key: a\n    name: 甲\n    do: think\n---\n"))
                .hasMessageContaining("think");
        assertThatThrownBy(() -> parse("---\nworktype: x\nsteps:\n  - key: a\n    name: 甲\n    do: work\n  - key: a\n    name: 乙\n    do: work\n---\n"))
                .hasMessageContaining("重复");
        assertThatThrownBy(() -> parse("---\nworktype: x\nsteps:\n  - key: a\n    name: 甲\n    do: work\n    sections: [概述]\n---\n"))
                .hasMessageContaining("sections");
        assertThatThrownBy(() -> parse("---\nworktype: x\nsteps:\n  - key: a\n    name: 甲\n    do: work\n  - key: r\n    name: 评审\n    do: review\n---\n"))
                .hasMessageContaining("acceptance");

        WorkType w = parse("---\nworktype: x\nsteps:\n  - key: a\n    name: 甲\n    do: work\n---\n## 甲\n做甲。\n");
        assertThat(w.steps()).extracting(WorkType.Step::key).containsExactly("a", "deliver");
        assertThat(w.guideFor(w.steps().get(0))).isEqualTo("做甲。");
        assertThat(WorkTypes.isWorkType("---\ngenre: tech-design\n---\n正文")).isFalse();
        assertThat(WorkTypes.body("---\ngenre: tech-design\n---\n正文")).isEqualTo("正文");
    }
}
