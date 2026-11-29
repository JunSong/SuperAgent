package com.superagent.worktypes;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** A work type's text: the built-in one reads as intended, and a mistake says what to fix. */
class WorkTypesTest {

    private static WorkType parse(String content) {
        return WorkTypes.parse("id", "测试", null, "personal", false, true, true, content);
    }

    @Test
    void theBuiltInTechDesignHasItsSixStepsEachWithAGuide() throws IOException {
        String text;
        try (InputStream in = WorkTypesTest.class.getResourceAsStream("/worktypes/tech-design.md")) {
            text = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        assertThat(WorkTypes.isWorkType(text)).isTrue();
        WorkType w = WorkTypes.parse(null, "写技术方案", null, "company", true, true, false, text);

        assertThat(w.steps()).extracting(WorkType.Step::name).containsExactly("确定目标", "理清现状", "业界调研", "写技术方案", "Review", "交付");
        assertThat(w.steps()).extracting(WorkType.Step::action).containsExactly(WorkType.Action.CONFIRM, WorkType.Action.WORK,
                WorkType.Action.WORK, WorkType.Action.WRITE, WorkType.Action.REVIEW, WorkType.Action.DELIVER);
        WorkType.Step write = w.steps().get(3);
        assertThat(write.standards()).contains("技术方案", "去 AI 味写作规范", "技术画图规范（统一分层卡片风格）");
        assertThat(write.sections()).contains(java.util.List.of("概述"), java.util.List.of("验收"), java.util.List.of("风险"));
        assertThat(w.acceptance()).hasSize(6);
        assertThat(w.deliverables()).containsExactly("md", "png");
        w.steps().forEach(st -> assertThat(w.guideFor(st)).as(st.name()).isNotBlank());
        assertThat(w.overview()).contains("技术方案");
    }

    @Test
    void everyBuiltInWritingWorkTypeReadsAndUsesTheNewFields() throws IOException {
        for (String file : java.util.List.of("tech-design", "tech-research", "wechat-article", "long-form")) {
            String text;
            try (InputStream in = WorkTypesTest.class.getResourceAsStream("/worktypes/" + file + ".md")) {
                text = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            }
            WorkType w = WorkTypes.parse(null, file, null, "company", true, true, false, text);
            WorkType.Step write = w.steps().stream().filter(x -> x.action() == WorkType.Action.WRITE).findFirst().orElseThrow();
            WorkType.Step review = w.steps().stream().filter(x -> x.action() == WorkType.Action.REVIEW).findFirst().orElseThrow();
            assertThat(write.checks()).as(file).isNotEmpty().allMatch(WorkType.CHECKS::contains);
            assertThat(review.reviewers()).as(file).hasSize(3);
            assertThat(w.acceptance()).as(file).isNotEmpty();
            w.steps().forEach(st -> assertThat(w.guideFor(st)).as(file + " " + st.name()).isNotBlank());
        }
        WorkType research = WorkTypes.parse(null, "r", null, "company", true, true, false,
                new String(WorkTypesTest.class.getResourceAsStream("/worktypes/tech-research.md").readAllBytes(), StandardCharsets.UTF_8));
        assertThat(research.repo()).isEqualTo(WorkType.Repo.OPTIONAL);
        assertThat(research.steps()).anyMatch(WorkType.Step::evidence);
        assertThat(research.steps().get(3).sections().get(0)).contains("问题和决策点", "决策点");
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
