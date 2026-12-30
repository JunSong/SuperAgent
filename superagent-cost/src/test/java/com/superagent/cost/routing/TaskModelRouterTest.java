package com.superagent.cost.routing;

import com.superagent.core.chat.AgentType;
import com.superagent.core.observability.ObsExperimentConfig;
import com.superagent.core.observability.ObsExperimentStore;
import com.superagent.core.task.Task;
import com.superagent.core.task.TaskModelChoice;
import com.superagent.core.task.TaskModelSelector.ReviewPurpose;
import com.superagent.core.task.TaskModelSelector.ReviewSignal;
import com.superagent.core.task.TaskSource;
import com.superagent.core.task.TaskStatus;
import com.superagent.cost.ModelPriceService;
import com.superagent.cost.ModelPriceService.Candidate;
import com.superagent.platform.provider.ModelCall;
import com.superagent.platform.settings.SettingsService;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The default model judges each task and picks the cheapest model able to do it; a failed task moves to the next
 * dearer model, step by step up to the default model.
 */
class TaskModelRouterTest {

    private final ModelPriceService prices = mock(ModelPriceService.class);
    private final SettingsService settings = mock(SettingsService.class);
    private final ModelCall call = mock(ModelCall.class);
    private final TaskModelRouter router = new TaskModelRouter(prices, settings, call);

    /** Cheapest first, as the price service lists them, with their tiers; "gpt-big" is the dearest but kept out of tasks. */
    private final List<Candidate> models = List.of(
            tiered("haiku", 0.8, 4.0, true, ModelPriceService.BASIC), tiered("glm", 1.0, 4.0, true, ModelPriceService.BASIC),
            tiered("sonnet", 3.0, 15.0, true, ModelPriceService.STANDARD), tiered("opus", 5.0, 25.0, true, ModelPriceService.ADVANCED),
            tiered("gpt-big", 15.0, 75.0, false, ModelPriceService.ADVANCED));

    TaskModelRouterTest() {
        when(prices.candidates()).thenReturn(models);
        when(settings.agentDefaultModel()).thenReturn("opus");
        when(prices.chatModels()).thenReturn(List.of("opus", "gpt-big"));
    }

    @Test
    void theDefaultModelJudgesAndOthersStepInWhenItCant() {
        when(call.ask(eq("opus"), anyString(), anyLong(), any())).thenThrow(new IllegalStateException("quota"));
        when(call.ask(eq("gpt-big"), anyString(), anyLong(), any())).thenReturn(
                "好的：{\"difficulty\":\"easy\",\"model\":\"glm\",\"reason\":\"照着整理，glm 够用\"}");

        TaskModelChoice c = router.choose(task("写周报", "sonnet")).orElseThrow();

        // The default model couldn't; the dearest other could judge (it just can't run tasks itself).
        assertThat(c).extracting(TaskModelChoice::by, TaskModelChoice::judge, TaskModelChoice::difficulty, TaskModelChoice::tier,
                TaskModelChoice::model).containsExactly(TaskModelChoice.BY_JUDGE, "gpt-big", "easy", ModelPriceService.BASIC, "glm");
        assertThat(c.candidates()).contains("普通档：\n- haiku | $0.8 / $4", "高级档：\n- opus | $5 / $25").doesNotContain("gpt-big");

        // A cheaper model than the difficulty suggests: the judge saw the task, so its pick stands.
        when(call.ask(eq("opus"), anyString(), anyLong(), any())).thenReturn("{\"difficulty\":\"medium\",\"model\":\"haiku\",\"reason\":\"常规\"}");
        TaskModelChoice medium = router.choose(task("写文档", "sonnet")).orElseThrow();
        assertThat(medium.model()).isEqualTo("haiku");
        assertThat(medium.reasoning()).doesNotContain("改用");
        // A model tasks can't use: the cheapest of its difficulty's tier (hard: advanced).
        when(call.ask(eq("opus"), anyString(), anyLong(), any())).thenReturn("{\"difficulty\":\"hard\",\"model\":\"gpt-big\",\"reason\":\"难\"}");
        assertThat(router.choose(task("重构", "sonnet")).orElseThrow().model()).isEqualTo("opus");

        // Nobody can judge: the default model, and the record says why.
        when(call.ask(anyString(), anyString(), anyLong(), any())).thenReturn("说不好");
        TaskModelChoice none = router.choose(task("调研", "sonnet")).orElseThrow();
        assertThat(none.by()).isEqualTo(TaskModelChoice.BY_FALLBACK);
        assertThat(none.model()).isEqualTo("opus");
        assertThat(none.reasoning()).contains("没能判断", "默认模型");
    }

    @Test
    void fixedModelsRunCheapestFirstWithoutJudgingAndFailRatherThanFallBack() {
        // gpt-big is off for tasks and "gone" can't run: both skipped.
        when(settings.taskFixedModels()).thenReturn(List.of("sonnet", "gpt-big", "glm", "gone"));

        TaskModelChoice first = router.choose(task("写周报", "opus")).orElseThrow();
        assertThat(first).extracting(TaskModelChoice::by, TaskModelChoice::model, TaskModelChoice::difficulty)
                .containsExactly(TaskModelChoice.BY_FIXED, "glm", null);
        assertThat(first.reasoning()).contains("gpt-big", "gone");
        assertThat(router.strongest(task("复杂任务", "opus")).orElseThrow().model()).isEqualTo("glm");
        org.mockito.Mockito.verifyNoInteractions(call);

        assertThat(router.escalate(task("x", "glm"), "boom").orElseThrow().model()).isEqualTo("sonnet");
        TaskModelChoice out = router.escalate(task("x", "sonnet"), "boom").orElseThrow();
        assertThat(out.refused()).isTrue();
        assertThat(out.reasoning()).contains("没有更贵的");

        when(settings.taskFixedModels()).thenReturn(List.of("gpt-big"));
        TaskModelChoice none = router.choose(task("x", "opus")).orElseThrow();
        assertThat(none.refused()).isTrue();
        assertThat(none.reasoning()).contains("都用不了");
    }

    @Test
    void anExperimentPicksTheVariantModelByTaskId() {
        ObsExperimentStore experiments = mock(ObsExperimentStore.class);
        when(settings.taskFixedModels()).thenReturn(List.of());
        when(experiments.config()).thenReturn(Optional.of(
                new ObsExperimentConfig("routing", true, "haiku", "sonnet", 1.0)));
        router.setExperiments(experiments);

        TaskModelChoice c = router.choose(task("写周报", "opus")).orElseThrow();

        assertThat(c.by()).isEqualTo(TaskModelChoice.BY_EXPERIMENT);
        assertThat(c.model()).isEqualTo("sonnet");
        assertThat(c.reasoning()).contains("对照实验 routing", "变体 B");
        verify(experiments).saveAssignment(any());
    }

    @Test
    void aFailedTaskMovesUpATierToItsCheapestModel() {
        TaskModelChoice up = router.escalate(task("x", "haiku"), "boom").orElseThrow();
        assertThat(up).extracting(TaskModelChoice::model, TaskModelChoice::tier).containsExactly("sonnet", ModelPriceService.STANDARD);
        assertThat(up.reasoning()).contains("升到标准档");
        assertThat(router.escalate(task("x", "glm"), "boom").orElseThrow().model()).isEqualTo("sonnet");
        TaskModelChoice last = router.escalate(task("x", "sonnet"), "boom").orElseThrow();
        assertThat(last.model()).isEqualTo("opus");
        assertThat(last.reasoning()).contains("高级档", "再失败就不再换");
        assertThat(router.escalate(task("x", "opus"), "boom")).isEmpty(); // the default, in the top tier: no further

        // Never down a tier: the default model in a lower tier than the one that failed is no step up.
        when(settings.agentDefaultModel()).thenReturn("haiku");
        assertThat(router.escalate(task("x", "opus"), "boom")).isEmpty();
    }

    @Test
    void tiersFollowPriceAcrossEveryListedModel() {
        var auto = ModelPriceService.autoTiers(List.of(model("a", 0.1, 0.4, true), model("b", 1, 4, true),
                model("c", 3, 15, true), model("d", 5, 25, true), model("e", 15, 75, true),
                new Candidate("f", "claude", null, null, null, null, null, null, false, true)));
        assertThat(auto).containsExactly(java.util.Map.entry("a", ModelPriceService.BASIC), java.util.Map.entry("b", ModelPriceService.BASIC),
                java.util.Map.entry("c", ModelPriceService.STANDARD), java.util.Map.entry("d", ModelPriceService.ADVANCED),
                java.util.Map.entry("e", ModelPriceService.ADVANCED), java.util.Map.entry("f", ModelPriceService.STANDARD));
        // A tier with nothing in it: the next one up, then down.
        List<Candidate> noBasic = List.of(tiered("s", 3, 15, true, ModelPriceService.STANDARD), tiered("o", 5, 25, true, ModelPriceService.ADVANCED));
        assertThat(TaskModelRouter.tierFor(noBasic, 0)).extracting(Candidate::id).containsExactly("s");
        assertThat(TaskModelRouter.tierFor(List.of(tiered("h", 1, 4, true, ModelPriceService.BASIC)), 2))
                .extracting(Candidate::id).containsExactly("h");
    }

    @Test
    void theReviewerIsAnotherModelFromAnotherVendorAndTheStrongestThere() {
        var any = java.util.Set.of("claude", "codex");
        List<Candidate> mixed = List.of(model("claude-haiku", 0.8, 4.0, true), model("glm-5", 1.0, 4.0, true),
                on("gpt-5", "codex", 2.0, 10.0), model("claude-sonnet", 3.0, 15.0, true), model("claude-opus", 5.0, 25.0, true));
        when(prices.candidates()).thenReturn(mixed);

        // Another vendor beats a dearer model of the developer's own; among them, the dearest.
        TaskModelChoice r = router.reviewer(task("x", "claude-sonnet"), ReviewPurpose.REVIEW, any).orElseThrow();
        assertThat(r).extracting(TaskModelChoice::by, TaskModelChoice::model, TaskModelChoice::cli)
                .containsExactly(TaskModelChoice.BY_REVIEWER, "gpt-5", "codex");
        assertThat(r.reasoning()).contains("claude-sonnet", "其他厂商");
        assertThat(r.candidates()).contains("claude-opus");
        // A model on a CLI that can't run here is no candidate.
        assertThat(router.reviewer(task("x", "claude-sonnet"), ReviewPurpose.REVIEW, java.util.Set.of("claude"))
                .orElseThrow().model()).isEqualTo("glm-5");

        // No other vendor: the strongest other model of the same one.
        when(prices.candidates()).thenReturn(models.subList(0, 4).stream().filter(c -> !c.id().equals("glm")).toList());
        assertThat(router.reviewer(task("x", "sonnet"), ReviewPurpose.REVIEW, any).orElseThrow().model()).isEqualTo("opus");

        // Only one model: that one, in a new conversation.
        when(prices.candidates()).thenReturn(List.of(model("sonnet", 3.0, 15.0, true)));
        TaskModelChoice self = router.reviewer(task("x", "sonnet"), ReviewPurpose.REVIEW, any).orElseThrow();
        assertThat(self.model()).isEqualTo("sonnet");
        assertThat(self.reasoning()).contains("只有这一个模型", "开新会话");

        // Fixed models: only among them, though a stronger model of another vendor could run.
        when(prices.candidates()).thenReturn(mixed);
        when(settings.taskFixedModels()).thenReturn(List.of("claude-haiku", "claude-sonnet"));
        assertThat(router.reviewer(task("x", "claude-sonnet"), ReviewPurpose.REVIEW, any).orElseThrow().model())
                .isEqualTo("claude-haiku");
    }

    @Test
    void aPlainTaskIsCheckedOnTheCheapestOtherModel() {
        var any = java.util.Set.of("claude");
        TaskModelChoice c = router.reviewer(task("x", "haiku"), ReviewPurpose.CHECK, any).orElseThrow();
        assertThat(c.model()).isEqualTo("glm");
        assertThat(c.reasoning()).contains("最便宜", "haiku");
        assertThat(router.reviewer(task("x", "sonnet"), ReviewPurpose.CHECK, any).orElseThrow().model()).isEqualTo("haiku");

        when(settings.taskFixedModels()).thenReturn(List.of("sonnet", "opus"));
        assertThat(router.reviewer(task("x", "sonnet"), ReviewPurpose.CHECK, any).orElseThrow().model()).isEqualTo("opus");
    }

    @Test
    void theReviewerStaysWithinTheTasksTierInsteadOfTakingTheDearestModel() {
        var any = java.util.Set.of("claude", "codex");
        when(prices.candidates()).thenReturn(List.of(
                new Candidate("claude-sonnet-5-5", "claude", 2.0, 10.0, null, null, "2026-09-28", "anthropic", false, true,
                        ModelPriceService.BASIC),
                new Candidate("gpt-6-sol", "codex", 2.0, 10.0, null, null, "2026-09-22", "openai", false, true,
                        ModelPriceService.STANDARD),
                new Candidate("gemini-4-argon", "claude", 4.0, 20.0, null, null, "2026-10-13", "google", false, true,
                        ModelPriceService.ADVANCED),
                new Candidate("gpt-6-astra", "codex", 10.0, 50.0, null, null, "2026-09-04", "openai", false, true,
                        ModelPriceService.ADVANCED)));

        // A basic-tier developer: the review is at least standard — not the dearest model in the catalogue.
        TaskModelChoice basic = router.reviewer(task("x", "claude-sonnet-5-5"), ReviewPurpose.REVIEW, any).orElseThrow();
        assertThat(basic.model()).isEqualTo("gpt-6-sol");
        assertThat(basic.reasoning()).contains("不低于标准档", "标准档");

        // An advanced-tier developer: an advanced reviewer, from another vendor.
        assertThat(router.reviewer(task("x", "gpt-6-astra"), ReviewPurpose.REVIEW, any).orElseThrow().model())
                .isEqualTo("gemini-4-argon");
    }

    @Test
    void aTaskSentBackFromReviewTwiceGetsAStrongerReviewer() {
        var any = java.util.Set.of("claude", "codex");
        when(prices.candidates()).thenReturn(List.of(
                new Candidate("claude-sonnet-5-5", "claude", 2.0, 10.0, null, null, "2026-09-28", "anthropic", false, true,
                        ModelPriceService.BASIC),
                new Candidate("gpt-6-sol", "codex", 2.0, 10.0, null, null, "2026-09-22", "openai", false, true,
                        ModelPriceService.STANDARD),
                new Candidate("gemini-4-argon", "claude", 4.0, 20.0, null, null, "2026-10-13", "google", false, true,
                        ModelPriceService.ADVANCED),
                new Candidate("gpt-6-astra", "codex", 10.0, 50.0, null, null, "2026-09-04", "openai", false, true,
                        ModelPriceService.ADVANCED)));

        // Without a reason to strengthen it, the basic developer's work is reviewed on the standard tier.
        assertThat(router.reviewer(task("x", "claude-sonnet-5-5"), ReviewPurpose.REVIEW, any, ReviewSignal.NONE)
                .orElseThrow().model()).isEqualTo("gpt-6-sol");

        // Two failed reviews in a row: the next review moves to the advanced tier, and says why.
        TaskModelChoice twice = router.reviewer(task("x", "claude-sonnet-5-5"), ReviewPurpose.REVIEW, any,
                new ReviewSignal(2, 0)).orElseThrow();
        assertThat(twice.model()).isEqualTo("gpt-6-astra");
        assertThat(twice.reasoning()).contains("打回升级", "连续 2 次审查打回", "高级档");

        // A single review that listed two bug-level issues counts as much as two failed reviews.
        TaskModelChoice many = router.reviewer(task("x", "claude-sonnet-5-5"), ReviewPurpose.REVIEW, any,
                new ReviewSignal(1, 2)).orElseThrow();
        assertThat(many.model()).isEqualTo("gpt-6-astra");
        assertThat(many.reasoning()).contains("打回升级", "2 个 bug 级问题");

        // One failed review with one bug-level issue is not enough: the reviewer stays as it was.
        TaskModelChoice once = router.reviewer(task("x", "claude-sonnet-5-5"), ReviewPurpose.REVIEW, any,
                new ReviewSignal(1, 1)).orElseThrow();
        assertThat(once.model()).isEqualTo("gpt-6-sol");
        assertThat(once.reasoning()).doesNotContain("打回升级");

        // An independent check is still the cheapest other model, whatever the reviews looked like.
        TaskModelChoice check = router.reviewer(task("x", "claude-sonnet-5-5"), ReviewPurpose.CHECK, any,
                new ReviewSignal(2, 2)).orElseThrow();
        assertThat(check.model()).isEqualTo("gpt-6-sol");
        assertThat(check.reasoning()).contains("独立检查").doesNotContain("打回升级");
    }

    private static Candidate model(String id, double in, double out, boolean forTasks) {
        return new Candidate(id, "claude", in, out, null, null, "2026-05-01", "anthropic", false, forTasks);
    }

    private static Candidate tiered(String id, double in, double out, boolean forTasks, String tier) {
        return new Candidate(id, "claude", in, out, null, null, "2026-05-01", "anthropic", false, forTasks, tier);
    }

    private static Candidate on(String id, String cli, double in, double out) {
        return new Candidate(id, cli, in, out, null, null, "2026-05-01", "openai", false, true);
    }

    private static Task task(String title, String model) {
        return taskInFlow(title, model, "general");
    }

    private static Task taskInFlow(String title, String model, String flow) {
        return new Task("t1", title, "说明", TaskSource.WEB_CHAT, null, null, flow, TaskStatus.PENDING, 0,
                BigDecimal.ZERO, model, AgentType.CLAUDE, null, "ada", null, Instant.now(), null, null, Instant.now(), null);
    }

    @Test
    void aProfileBelowTheBarTakesAModelOutOfThatKindOfWork() {
        // Only sonnet has a profile, and it rates sonnet poor at coding.
        java.util.Map<String, String> profile = new java.util.HashMap<>();
        profile.put("route.capability.sonnet",
                "{\"scores\":{\"coding\":0.2},\"modalities\":[\"text\"],\"version\":1,\"updatedAt\":1}");
        when(settings.taskFixedModels()).thenReturn(List.of());
        router.setCapabilities(new com.superagent.cost.ModelCapabilities(new com.superagent.core.settings.SystemSettingStore() {
            @Override public java.util.Map<String, String> all() { return new java.util.HashMap<>(profile); }
            @Override public void put(String key, String value) { profile.put(key, value == null ? "" : value); }
        }));
        when(call.ask(eq("opus"), anyString(), anyLong(), any())).thenReturn(
                "{\"difficulty\":\"medium\",\"model\":\"sonnet\",\"reason\":\"够用\"}");

        TaskModelChoice c = router.choose(taskInFlow("改代码", "haiku", "coding")).orElseThrow();

        assertThat(c.model()).as("the judge named sonnet, but the profile rules it out here").isNotEqualTo("sonnet");
        assertThat(c.candidates()).contains("已排除", "sonnet", "coding");
    }
    @Test
    void scoringPicksTheBestValueRatherThanTheJudgesFavourite() {
        profile(java.util.Map.of(
                "haiku", "{\"scores\":{\"coding\":0.6},\"version\":1,\"updatedAt\":1}",
                "sonnet", "{\"scores\":{\"coding\":0.9},\"version\":1,\"updatedAt\":1}",
                "opus", "{\"scores\":{\"coding\":0.95},\"version\":1,\"updatedAt\":1}"));
        // The judge goes for the dearest model; the scores and prices say haiku is the better buy.
        when(call.ask(eq("opus"), anyString(), anyLong(), any())).thenReturn(
                "{\"difficulty\":\"medium\",\"model\":\"opus\",\"reason\":\"要写得稳\"}");

        TaskModelChoice c = router.choose(taskInFlow("改代码", "haiku", "coding")).orElseThrow();

        assertThat(c.model()).isEqualTo("haiku");
        assertThat(c.reasoning()).contains("打分", "能力占六成", "haiku");
    }

    @Test
    void theSameProfileAndPricesAlwaysPickTheSameModelAndTiesGoToTheCheaper() {
        profile(java.util.Map.of(
                "haiku", "{\"scores\":{\"coding\":0.8},\"version\":1,\"updatedAt\":1}",
                "sonnet", "{\"scores\":{\"coding\":0.8},\"version\":1,\"updatedAt\":1}"));
        when(call.ask(eq("opus"), anyString(), anyLong(), any())).thenReturn(
                "{\"difficulty\":\"medium\",\"model\":\"sonnet\",\"reason\":\"都行\"}");

        String first = router.choose(taskInFlow("改代码", "haiku", "coding")).orElseThrow().model();
        String second = router.choose(taskInFlow("改代码", "haiku", "coding")).orElseThrow().model();

        assertThat(first).as("same inputs, same model").isEqualTo(second);
        assertThat(first).as("equal ability: the cheaper one wins").isEqualTo("haiku");
    }

    /** The company's profiles as raw settings rows, for the tests above. */
    private void profile(java.util.Map<String, String> rows) {
        when(settings.taskFixedModels()).thenReturn(List.of());
        java.util.Map<String, String> copy = new java.util.HashMap<>(rows);
        rows.forEach((model, json) -> copy.put("route.capability." + model, json));
        router.setCapabilities(new com.superagent.cost.ModelCapabilities(
                new com.superagent.core.settings.SystemSettingStore() {
                    @Override public java.util.Map<String, String> all() { return new java.util.HashMap<>(copy); }
                    @Override public void put(String key, String value) { copy.put(key, value == null ? "" : value); }
                }));
    }

    @Test
    void aTaskWhoseFilesNeedVisionIsNotGivenToATextOnlyModel() {
        profile(java.util.Map.of("sonnet",
                "{\"scores\":{\"coding\":0.9},\"modalities\":[\"text\"],\"version\":1,\"updatedAt\":1}"));
        var files = mock(com.superagent.core.file.WorkFileStore.class);
        when(files.modalitiesOfTask(org.mockito.ArgumentMatchers.anyString()))
                .thenReturn(java.util.Set.of("text", "vision"));
        router.setFiles(files);
        when(call.ask(eq("opus"), anyString(), anyLong(), any())).thenReturn(
                "{\"difficulty\":\"medium\",\"model\":\"sonnet\",\"reason\":\"够用\"}");

        TaskModelChoice c = router.choose(taskInFlow("看图改代码", "haiku", "coding")).orElseThrow();

        assertThat(c.candidates()).contains("已排除", "sonnet", "vision");
        assertThat(c.model()).isNotEqualTo("sonnet");
    }

    @Test
    void theCompanyCanWeightPriceOverAbilityOrTheOtherWayRound() {
        profile(java.util.Map.of(
                "haiku", "{\"scores\":{\"coding\":0.6},\"modalities\":[\"text\"],\"version\":1,\"updatedAt\":1}",
                "opus", "{\"scores\":{\"coding\":0.95},\"modalities\":[\"text\"],\"version\":1,\"updatedAt\":1}"));
        when(call.ask(eq("opus"), anyString(), anyLong(), any())).thenReturn(
                "{\"difficulty\":\"medium\",\"model\":\"haiku\",\"reason\":\"够用\"}");

        weights(0.0); // price only
        assertThat(router.choose(taskInFlow("改代码", "haiku", "coding")).orElseThrow().model()).isEqualTo("haiku");

        weights(1.0); // ability only
        assertThat(router.choose(taskInFlow("改代码", "haiku", "coding")).orElseThrow().model()).isEqualTo("opus");

        assertThatThrownBy(() -> router.saveAbilityWeight(1.5)).isInstanceOf(IllegalArgumentException.class);
    }

    /** The company's weighting row, as the settings store would hold it. */
    private void weights(double weight) {
        java.util.Map<String, String> rows = new java.util.HashMap<>();
        rows.put(TaskModelRouter.ABILITY_WEIGHT_KEY, String.valueOf(weight));
        router.setWeights(new com.superagent.core.settings.SystemSettingStore() {
            @Override public java.util.Map<String, String> all() { return new java.util.HashMap<>(rows); }
            @Override public void put(String key, String value) { rows.put(key, value == null ? "" : value); }
        });
    }

    @Test
    void theRulesVersionIsStableAndMovesWithTheTiers() {
        String first = router.rulesVersion();
        assertThat(first).startsWith(TaskModelRouter.RULES + "-");
        assertThat(router.rulesVersion()).isEqualTo(first); // same models and tiers: the same version

        when(prices.candidates()).thenReturn(List.of(
                tiered("haiku", 0.8, 4.0, true, ModelPriceService.STANDARD), tiered("glm", 1.0, 4.0, true, ModelPriceService.BASIC),
                tiered("sonnet", 3.0, 15.0, true, ModelPriceService.STANDARD), tiered("opus", 5.0, 25.0, true, ModelPriceService.ADVANCED),
                tiered("gpt-big", 15.0, 75.0, false, ModelPriceService.ADVANCED)));
        assertThat(router.rulesVersion()).isNotEqualTo(first); // a model changed tier: the defaults are not comparable
    }

    @Test
    void taskModelAllowlistExcludesModelsNotAllowedForTasks() {
        assertThat(router.taskModels()).extracting(com.superagent.core.task.TaskModelSelector.ModelOption::model)
                .contains("haiku", "sonnet", "opus").doesNotContain("gpt-big");
    }

}
