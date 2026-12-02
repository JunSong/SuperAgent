package com.superagent.plugin.writing;

import com.superagent.worktypes.WorkType;
import com.superagent.worktypes.WorkTypes;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/** The plugin's built-in work types read as intended by the work type engine, naming only this plugin's checks and reviewers. */
class WritingWorkTypesTest {

    private static final WorkTypes.Known KNOWN = new WorkTypes.Known(new WritingChecks().checks().keySet(),
            new WritingReviewers().reviewers().stream().map(com.superagent.plugin.api.Reviewer::name).collect(Collectors.toSet()));

    @Test
    void theBuiltInTechDesignHasItsSixStepsEachWithAGuide() throws IOException {
        String text;
        try (InputStream in = WritingWorkTypesTest.class.getResourceAsStream("/worktypes/tech-design.md")) {
            text = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        assertThat(WorkTypes.isWorkType(text)).isTrue();
        WorkType w = WorkTypes.parse(null, "写技术方案", null, "company", true, true, false, text, KNOWN);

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
            try (InputStream in = WritingWorkTypesTest.class.getResourceAsStream("/worktypes/" + file + ".md")) {
                text = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            }
            WorkType w = WorkTypes.parse(null, file, null, "company", true, true, false, text, KNOWN);
            WorkType.Step write = w.steps().stream().filter(x -> x.action() == WorkType.Action.WRITE).findFirst().orElseThrow();
            WorkType.Step review = w.steps().stream().filter(x -> x.action() == WorkType.Action.REVIEW).findFirst().orElseThrow();
            assertThat(write.checks()).as(file).isNotEmpty().allMatch(KNOWN.checks()::contains);
            assertThat(review.reviewers()).as(file).hasSize(3);
            assertThat(w.acceptance()).as(file).isNotEmpty();
            w.steps().forEach(st -> assertThat(w.guideFor(st)).as(file + " " + st.name()).isNotBlank());
        }
        WorkType research = WorkTypes.parse(null, "r", null, "company", true, true, false,
                new String(WritingWorkTypesTest.class.getResourceAsStream("/worktypes/tech-research.md").readAllBytes(), StandardCharsets.UTF_8), KNOWN);
        assertThat(research.repo()).isEqualTo(WorkType.Repo.OPTIONAL);
        assertThat(research.steps()).anyMatch(WorkType.Step::evidence);
        assertThat(research.steps().get(3).sections().get(0)).contains("问题和决策点", "决策点");
    }


    @Test
    void itsSkillsAreTheFourWorkTypesAndTheirGenreStandards() {
        assertThat(new WritingSkills().skills()).extracting(s -> s.name())
                .contains("写技术方案", "写技术调研", "写公众号文章", "写长文", "技术方案", "技术调研", "公众号文章", "通用长文");
    }
}
