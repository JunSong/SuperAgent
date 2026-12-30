package com.superagent.cost;

import com.superagent.core.observability.ObsStatsStore;
import com.superagent.core.settings.SystemSettingStore;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Proposals come from what tasks showed, wait for an admin, and only then touch a profile. */
class ModelCapabilityProposalsTest {

    private final Map<String, String> rows = new HashMap<>();
    private final SystemSettingStore store = new SystemSettingStore() {
        @Override public Map<String, String> all() { return new HashMap<>(rows); }
        @Override public void put(String key, String value) { rows.put(key, value == null ? "" : value); }
    };
    private final ModelCapabilities capabilities = new ModelCapabilities(store);
    private final ObsStatsStore stats = mock(ObsStatsStore.class);
    private final ModelCapabilityProposals proposals = new ModelCapabilityProposals(store, capabilities);

    ModelCapabilityProposalsTest() {
        proposals.setStats(stats);
    }

    @Test
    void aProposalComesFromTheWeeksOutcomesAndWaitsForAnAdmin() {
        // 40 successes and 10 reworks on coding: 0.8, against a profile that says 0.5.
        when(stats.quality(any(), any(), org.mockito.ArgumentMatchers.eq(true))).thenReturn(List.of(
                new ObsStatsStore.QualityRow("coding", "opus", "SUCCESS", 40, 40),
                new ObsStatsStore.QualityRow("coding", "opus", "REWORK", 10, 10)));

        var created = proposals.generate();

        assertThat(created).singleElement().satisfies(p -> {
            assertThat(p.model()).isEqualTo("opus");
            assertThat(p.tag()).isEqualTo("coding");
            assertThat(p.score()).isEqualTo(0.8);
            assertThat(p.status()).isEqualTo("PENDING");
        });
        assertThat(proposals.list()).hasSize(1);
        assertThat(capabilities.get("opus")).as("nothing changed by generating").isEmpty();

        var approved = proposals.approve(created.get(0).id()).orElseThrow();
        assertThat(approved.status()).isEqualTo("APPROVED");
        assertThat(capabilities.get("opus").orElseThrow().scores()).containsEntry("coding", 0.8);
        assertThat(proposals.list()).isEmpty();
    }

    @Test
    void tooFewRunsOrASmallMoveProposesNothing() {
        when(stats.quality(any(), any(), org.mockito.ArgumentMatchers.eq(true))).thenReturn(List.of(
                new ObsStatsStore.QualityRow("coding", "thin", "SUCCESS", 5, 5),
                new ObsStatsStore.QualityRow("coding", "thin", "REWORK", 2, 2),
                new ObsStatsStore.QualityRow("coding", "steady", "SUCCESS", 55, 55),
                new ObsStatsStore.QualityRow("coding", "steady", "REWORK", 5, 5))); // 0.92 against a stored 0.9
        capabilities.update("steady", Map.of("coding", 0.9), List.of("text"), null, null);

        assertThat(proposals.generate()).isEmpty();
    }

    @Test
    void approvingNoLongerWaitsForTheEvaluationSetAndTheSetStaysAManualSmokeCheck() {
        when(stats.quality(any(), any(), org.mockito.ArgumentMatchers.eq(true))).thenReturn(List.of(
                new ObsStatsStore.QualityRow("coding", "opus", "SUCCESS", 40, 40),
                new ObsStatsStore.QualityRow("coding", "opus", "REWORK", 10, 10)));
        var proposal = proposals.generate().get(0);

        ModelEvaluations evaluations = new ModelEvaluations(store);
        var call = mock(com.superagent.platform.provider.ModelCall.class);
        when(call.ask(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.anyLong(), any())).thenReturn("下面是一个函数：…");
        evaluations.setCall(call);
        evaluations.saveSet(Map.of("coding", List.of(new ModelEvaluations.Prompt("写一个函数", "函数"))));

        // The model has not been evaluated, and the proposal still goes through: real task outcomes are the evidence.
        assertThat(evaluations.results()).isEmpty();
        assertThat(proposals.approve(proposal.id())).isPresent();
        assertThat(capabilities.get("opus").orElseThrow().scores()).containsEntry("coding", 0.8);

        // The evaluation set remains available as an optional smoke check.
        assertThat(evaluations.evaluate("opus", "coding").orElseThrow().ok()).isTrue();
    }

    @Test
    void aProposalShowsTheSampleBehindItsScoreAndUserFeedbackDoesNotChangeIt() {
        when(stats.quality(any(), any(), org.mockito.ArgumentMatchers.eq(true))).thenReturn(List.of(
                new ObsStatsStore.QualityRow("coding", "opus", "SUCCESS", 40, 40),
                new ObsStatsStore.QualityRow("coding", "opus", "REWORK", 10, 10),
                new ObsStatsStore.QualityRow("coding", "opus", "HUMAN_INTERVENTION", 2, 2),
                new ObsStatsStore.QualityRow("coding", "opus", "USER_ACCEPT", 5, 5),
                new ObsStatsStore.QualityRow("coding", "opus", "USER_EDIT", 3, 3)));

        var proposal = proposals.generate().get(0);

        assertThat(proposal.success()).isEqualTo(40);
        assertThat(proposal.rework()).isEqualTo(10);
        assertThat(proposal.human()).isEqualTo(2);
        assertThat(proposal.runs()).isEqualTo(52);
        assertThat(proposal.score()).as("user feedback is shown beside the outcomes, not folded into the score")
                .isEqualTo(0.77);
        assertThat(proposal.userAccept()).isEqualTo(5);
        assertThat(proposal.userEdit()).isEqualTo(3);

        var approved = proposals.approve(proposal.id()).orElseThrow();
        assertThat(approved.success()).isEqualTo(40);
        assertThat(approved.userAccept()).isEqualTo(5);
    }

    @Test
    void aNewModelVersionAsksForItsProfileToBeCheckedAgain() {
        capabilities.update("opus", Map.of("coding", 0.9), List.of("text"), null, null);
        ModelPriceService prices = mock(ModelPriceService.class);
        when(prices.releases()).thenReturn(Map.of("opus", "2026-01-01"), Map.of("opus", "2026-02-01"));

        assertThat(proposals.checkReleases(prices)).as("the first reading only sets the snapshot").isEmpty();

        var created = proposals.checkReleases(prices);
        assertThat(created).singleElement().satisfies(p -> {
            assertThat(p.source()).contains("模型发版", "2026-01-01", "2026-02-01");
            assertThat(p.score()).as("the score is carried over; the point is that someone looks").isEqualTo(0.9);
        });

        proposals.approve(created.get(0).id());
        var after = capabilities.get("opus").orElseThrow();
        assertThat(after.scores()).containsEntry("coding", 0.9);
        assertThat(after.version()).isEqualTo(2);
    }

    @Test
    void outcomesFromDifferentWorkTypesAreProposedSeparately() {
        when(stats.quality(any(), any(), org.mockito.ArgumentMatchers.eq(true))).thenReturn(List.of(
                new ObsStatsStore.QualityRow("coding", "opus", "SUCCESS", 30, 30),
                new ObsStatsStore.QualityRow("coding", "opus", "REWORK", 10, 10),
                new ObsStatsStore.QualityRow("writing", "opus", "SUCCESS", 25, 25)));

        var created = proposals.generate();

        assertThat(created).hasSize(2);
        assertThat(created.get(0).tag()).isEqualTo("coding");
        assertThat(created.get(0).score()).isEqualTo(0.75);
        assertThat(created.get(1).tag()).isEqualTo("writing");
        assertThat(created.get(1).score()).isEqualTo(1.0);
    }

    @Test
    void rejectingLeavesTheProfileAloneAndRollbackUndoesTheLastSave() {
        capabilities.update("opus", Map.of("coding", 0.9), List.of("text"), null, null);
        when(stats.quality(any(), any(), org.mockito.ArgumentMatchers.eq(true))).thenReturn(List.of(
                new ObsStatsStore.QualityRow("coding", "opus", "SUCCESS", 20, 20),
                new ObsStatsStore.QualityRow("coding", "opus", "REWORK", 30, 30)));
        var created = proposals.generate().get(0);

        proposals.reject(created.id());

        assertThat(capabilities.get("opus").orElseThrow().scores()).containsEntry("coding", 0.9);
        assertThat(proposals.list()).isEmpty();

        capabilities.update("opus", Map.of("coding", 0.3), List.of("text"), null, null);
        assertThat(capabilities.rollback("opus").orElseThrow().scores()).containsEntry("coding", 0.9);
    }
}
