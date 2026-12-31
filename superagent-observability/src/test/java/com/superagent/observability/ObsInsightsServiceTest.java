package com.superagent.observability;

import com.superagent.core.observability.ObsStatus;
import com.superagent.core.task.TaskModelChoice;
import com.superagent.core.task.TaskModelChoiceStore;
import com.superagent.core.task.TaskStore;
import com.superagent.core.tenant.TenantContext;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Drill-downs, quality and cost views, run down to the SQL on H2. */
class ObsInsightsServiceTest {

    private final ObsH2 db = new ObsH2();
    private final ObsInsightsService service = new ObsInsightsService(db.detail, mock(TaskStore.class), db.stats);
    private final Instant now = Instant.now();

    @Test
    void breakdownByPersonAddsEachRunsLedgerCost() {
        TenantContext.run(ObsH2.COMPANY, () -> {
            run("a", "ada", ObsStatus.OK, 1.0, Map.of());
            run("b", "ada", ObsStatus.ERROR, 2.0, Map.of());
            run("c", "bob", ObsStatus.OK, 0.5, Map.of());

            var rows = service.breakdown(null, now.plusSeconds(60), "user");

            assertThat(rows).extracting(r -> r.key()).containsExactly("ada", "bob");
            assertThat(rows.get(0)).satisfies(r -> {
                assertThat(r.traces()).isEqualTo(2);
                assertThat(r.done()).isEqualTo(1);
                assertThat(r.failed()).isEqualTo(1);
                assertThat(r.costUsd()).isEqualTo(3.0);
            });
            assertThat(service.breakdown(null, now.plusSeconds(60), "project")).singleElement()
                    .satisfies(r -> assertThat(r.key()).isEqualTo("（无）"));
        });
    }

    @Test
    void costInsightsSeparateWasteAndFlagTasksFarAboveTheMedian() {
        TenantContext.run(ObsH2.COMPANY, () -> {
            run("a", "ada", ObsStatus.OK, 1.0, Map.of());
            db.detail.saveModelCall(ObsH2.call("task:a", "claude", 0.2, ObsStatus.ERROR, now));
            run("b", "ada", ObsStatus.OK, 1.0, Map.of());
            run("c", "ada", ObsStatus.OK, 10.0, Map.of("title", "大任务"));
            run("d", "ada", ObsStatus.ERROR, 3.0, Map.of());

            var c = service.costs(null, now.plusSeconds(60));

            assertThat(c.totalUsd()).isCloseTo(15.2, within(1e-9));
            assertThat(c.failedRunUsd()).isEqualTo(3.0);
            assertThat(c.errorCallUsd()).isCloseTo(0.2, within(1e-9));
            assertThat(c.successes()).isEqualTo(3);
            assertThat(c.costPerSuccessUsd()).isCloseTo(12.2 / 3, within(1e-9));
            assertThat(c.medianTaskUsd()).isCloseTo(2.1, within(1e-9)); // 1, 1.2, 3, 10
            assertThat(c.anomalies()).singleElement().satisfies(a -> {
                assertThat(a.traceId()).isEqualTo("task:c");
                assertThat(a.title()).isEqualTo("大任务");
            });
        });
    }

    @Test
    void storageAndOutsideCallsAreEstimatedAtTheCompanyPrices() {
        ObsSettingsService settings = mock(ObsSettingsService.class);
        when(settings.current()).thenReturn(new ObsCompanySettings(0, 0, 0, 0, 20, 0, 0, false, "", Map.of(), 30, 396,
                0.5, 0.01));
        service.setSettings(settings);
        com.superagent.core.file.WorkFileStore files = mock(com.superagent.core.file.WorkFileStore.class);
        when(files.storedBytes()).thenReturn(2_000_000_000L);
        service.setFiles(files);
        TenantContext.run(ObsH2.COMPANY, () -> {
            run("a", "ada", ObsStatus.OK, 1.0, Map.of());
            span("m1", com.superagent.core.observability.ObsKind.MCP, 1);
            span("h1", com.superagent.core.observability.ObsKind.HTTP, 1);
            span("h2", com.superagent.core.observability.ObsKind.MODEL, 1); // not an outside call

            var c = service.costs(null, now.plusSeconds(60));

            assertThat(c.storageBytes()).isEqualTo(2_000_000_000L);
            assertThat(c.storageUsd()).as("2 GB at $0.5").isCloseTo(1.0, within(1e-9));
            assertThat(c.externalMcp()).isEqualTo(1);
            assertThat(c.externalHttp()).isEqualTo(1);
            assertThat(c.externalUsd()).as("2 calls at $0.01").isCloseTo(0.02, within(1e-9));
        });
    }

    @Test
    void withoutPricesTheResourcesShowTheirAmountButNoMoney() {
        TenantContext.run(ObsH2.COMPANY, () -> {
            run("a", "ada", ObsStatus.OK, 1.0, Map.of());
            span("m1", com.superagent.core.observability.ObsKind.MCP, 1);

            var c = service.costs(null, now.plusSeconds(60));

            assertThat(c.externalMcp()).isEqualTo(1);
            assertThat(c.externalUsd()).isZero();
            assertThat(c.storageUsd()).isZero();
        });
    }

    @Test
    void theBaselineAdvisesPerKindOfWorkAndSuggestsAReviewCap() {
        TaskModelChoiceStore choices = mock(TaskModelChoiceStore.class);
        when(choices.list(anyString())).thenReturn(rounds(9));
        service.setChoices(choices);
        TenantContext.run(ObsH2.COMPANY, () -> {
            run("a", "ada", ObsStatus.OK, 5, Map.of("flow", "coding", "routing", "escalation"));
            run("b", "ada", ObsStatus.OK, 5, Map.of("flow", "coding", "routing", "escalation"));
            run("c", "ada", ObsStatus.ERROR, 1, Map.of("flow", "coding"));
            quality("a", com.superagent.core.observability.QualityType.REWORK);
            quality("b", com.superagent.core.observability.QualityType.REWORK);

            var b = service.baseline(null, now.plusSeconds(60));

            var coding = b.rows().stream().filter(r -> "coding".equals(r.flow())).findFirst().orElseThrow();
            assertThat(coding.tasks()).isEqualTo(3);
            assertThat(coding.perSuccessUsd()).as("11 spent over 2 successes").isCloseTo(5.5, within(1e-9));
            assertThat(coding.escalatedShare()).isCloseTo(2.0 / 3, within(1e-9));
            assertThat(coding.reworkShare()).isCloseTo(2.0 / 3, within(1e-9));
            assertThat(coding.advice()).contains("ESCALATION_HIGH", "FAILURE_HIGH", "REWORK_HIGH",
                    "REVIEW_ROUNDS_HIGH");
            assertThat(coding.suggestedTier()).as("it keeps climbing: start higher").isEqualTo("advanced");
            assertThat(coding.suggestedRounds()).as("p95 nine rounds plus two").isEqualTo(11);
            assertThat(coding.suggestedCapUsd()).as("twice the $5 p95 task cost, rounded up to $10").isEqualTo(10.0);
            assertThat(b.review().p95Rounds()).isEqualTo(9);
            assertThat(b.review().suggestedRounds()).as("p95 plus two, within 3..40").isEqualTo(11);
        });
    }

    @Test
    void aKindOfWorkThatNeverClimbsButCostsFarMoreThanTheRestShouldStartLower() {
        TenantContext.run(ObsH2.COMPANY, () -> {
            for (int i = 0; i < 4; i++) {
                run("d" + i, "ada", ObsStatus.OK, 10, Map.of("flow", "docs"));     // $10 a success, never escalates
                run("c" + i, "ada", ObsStatus.OK, 1, Map.of("flow", "coding"));    // $1 a success, never escalates
            }

            var rows = service.baseline(null, now.plusSeconds(60));

            assertThat(rows.rows()).filteredOn(r -> "docs".equals(r.flow())).singleElement()
                    .satisfies(r -> assertThat(r.suggestedTier()).isEqualTo("basic"));
            assertThat(rows.rows()).filteredOn(r -> "coding".equals(r.flow())).singleElement()
                    .satisfies(r -> assertThat(r.suggestedTier()).isNull());
        });
    }

    @Test
    void qualityIsRatedPerKindOfWorkAndModel() {
        TenantContext.run(ObsH2.COMPANY, () -> {
            run("a", "ada", ObsStatus.OK, 1, Map.of("flow", "general", "model", "haiku"));
            run("b", "ada", ObsStatus.ERROR, 1, Map.of("flow", "general", "model", "haiku"));
            run("c", "ada", ObsStatus.OK, 1, Map.of("flow", "coding", "model", "opus"));
            signal("a", 1);
            signal("b", 0);
            signal("c", 1);

            var rows = service.quality(null, now.plusSeconds(60));

            assertThat(rows).satisfiesExactly(
                    coding -> assertThat(coding.rate()).isEqualTo(1.0),
                    general -> {
                        assertThat(general.model()).isEqualTo("haiku");
                        assertThat(general.count()).isEqualTo(2);
                        assertThat(general.rate()).isEqualTo(0.5);
                    });
        });
    }

    @Test
    void routingSaysWhenItCountedOnlyTheNewestTasks() {
        TaskModelChoiceStore choices = mock(TaskModelChoiceStore.class);
        when(choices.list(anyString())).thenReturn(List.of(new TaskModelChoice("t", 1, TaskModelChoice.BY_JUDGE,
                "easy", "basic", "haiku", "claude", "opus", "", "", now)));
        service.setChoices(choices);
        TenantContext.run(ObsH2.COMPANY, () -> {
            for (int i = 0; i <= ObsInsightsService.ROUTING_TASKS; i++) {
                db.detail.saveTrace(ObsH2.task("t" + i, "ada", ObsStatus.OK, now.minusSeconds(i), 10, Map.of()));
            }

            var r = service.routing(null, now.plusSeconds(60));

            assertThat(r.truncated()).isTrue();
            assertThat(r.tasksCounted()).isEqualTo(ObsInsightsService.ROUTING_TASKS);
            assertThat(r.rows()).singleElement().satisfies(row -> assertThat(row.count()).isEqualTo(ObsInsightsService.ROUTING_TASKS));
        });
    }

    @Test
    void modelResultsShowOutcomesAndCostPerModelAndKindOfWork() {
        TenantContext.run(ObsH2.COMPANY, () -> {
            run("a", "ada", ObsStatus.OK, 1, Map.of("flow", "general", "model", "haiku"));
            run("b", "ada", ObsStatus.ERROR, 2, Map.of("flow", "general", "model", "haiku"));
            run("c", "ada", ObsStatus.OK, 3, Map.of("flow", "coding", "model", "opus"));

            var rows = service.modelResults(null, now.plusSeconds(60));

            assertThat(rows).satisfiesExactlyInAnyOrder(
                    general -> {
                        assertThat(general.model()).isEqualTo("haiku");
                        assertThat(general.flow()).isEqualTo("general");
                        assertThat(general.tasks()).isEqualTo(2);
                        assertThat(general.done()).isEqualTo(1);
                        assertThat(general.failed()).isEqualTo(1);
                        assertThat(general.successRate()).isEqualTo(0.5);
                        assertThat(general.costUsd()).isEqualTo(3.0);
                        assertThat(general.perSuccessUsd()).isEqualTo(3.0);
                    },
                    coding -> {
                        assertThat(coding.model()).isEqualTo("opus");
                        assertThat(coding.flow()).isEqualTo("coding");
                        assertThat(coding.tasks()).isEqualTo(1);
                        assertThat(coding.done()).isEqualTo(1);
                        assertThat(coding.successRate()).isEqualTo(1.0);
                        assertThat(coding.perSuccessUsd()).isEqualTo(3.0);
                    });
        });
    }

    private void run(String id, String user, ObsStatus status, double cost, Map<String, Object> summary) {
        db.detail.saveTrace(ObsH2.task(id, user, status, now.minusSeconds(60), 1_000, summary));
        db.detail.saveModelCall(ObsH2.call("task:" + id, "claude", cost, ObsStatus.OK, now));
    }

    private void span(String id, com.superagent.core.observability.ObsKind kind, double sampleRate) {
        db.detail.saveSpan(new com.superagent.core.observability.ObsSpan(id, "task:a", null, kind,
                kind.name().toLowerCase(), null, 1, now, now.plusMillis(5), ObsStatus.OK, null, null, null, null, null,
                null, null, null, Map.of(), sampleRate));
    }

    private void signal(String task, double value) {
        quality(task, com.superagent.core.observability.QualityType.SUCCESS, value);
    }

    private void quality(String task, com.superagent.core.observability.QualityType type) {
        quality(task, type, 1);
    }

    private void quality(String task, com.superagent.core.observability.QualityType type, double value) {
        db.detail.saveQuality(new com.superagent.core.observability.QualitySignal(java.util.UUID.randomUUID().toString(),
                "task:" + task, task, type, value, "SYSTEM", 1.0, now));
    }

    /** A task's model choices: {@code reviewers} review rounds after one judge pick. */
    private List<TaskModelChoice> rounds(int reviewers) {
        List<TaskModelChoice> out = new java.util.ArrayList<>();
        out.add(new TaskModelChoice("t", 1, TaskModelChoice.BY_JUDGE, "medium", "standard", "opus", "claude", null,
                "", "", now));
        for (int i = 0; i < reviewers; i++) {
            out.add(new TaskModelChoice("t", i + 2, TaskModelChoice.BY_REVIEWER, "medium", "standard", "opus",
                    "claude", null, "", "", now));
        }
        return out;
    }
}
