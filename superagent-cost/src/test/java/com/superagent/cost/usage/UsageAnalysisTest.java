package com.superagent.cost.usage;

import com.superagent.api.usage.UsageDtos;
import com.superagent.core.usage.UsageRecord;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** What the analysis reads out of a period: the dearest turns and why, and what to change. */
class UsageAnalysisTest {

    private static final Instant T = Instant.parse("2026-11-28T00:00:00Z");

    private static UsageRecord reply(String msg, String model, double cost, int requests, int tools, long context,
                                     long output, String outcome) {
        return new UsageRecord("r-" + msg + model, T, "ada", "chat", "a1", null, "s1", "claude", model, 10, 1000, 0, 0,
                output, 0, context, cost, null, msg, "p1", null, requests, tools, 1000, outcome);
    }

    private final UsageAnalysis.Lookup look = new UsageAnalysis.Lookup() {
        @Override public String agentName(String agentId) { return "开发"; }
        @Override public String taskTitle(String taskId) { return "任务 " + taskId; }
        @Override public String taskKind(String taskId) { return taskId.startsWith("c") ? "coding" : "general"; }
        @Override public String userName(String user) { return "Ada"; }
        @Override public String projectName(String projectId) { return "项目一"; }
        @Override public String tier(String model) { return "opus".equals(model) ? "advanced" : "standard"; }
        @Override public String standardModel() { return "sonnet"; }
        @Override public Double onStandard(UsageRecord r) { return r.costUsd() / 5; }
    };

    @Test
    void readsTheDearestTurnsWithWhyAndWhatToChange() {
        List<UsageRecord> records = List.of(
                reply("m1", "opus", 40.0, 300, 280, 600_000, 50_000, "ok"),   // a big job done in the chat
                reply("m2", "opus", 1.0, 1, 0, 20_000, 800, "ok"),            // a simple answer on an advanced model
                reply("m3", "sonnet", 0.5, 2, 1, 20_000, 500, "stopped"),
                new UsageRecord("t", T, "ada", "task", "a1", "t1", null, "claude", "sonnet", 1, 1, 0, 0, 1, 0, 0, 2.0,
                        null, "turn-1", "p1", "develop", 5, 4, 100, "ok"),
                new UsageRecord("t2", T, "ada", "task", "a1", "t1", null, "claude", "sonnet", 1, 1, 0, 0, 1, 0, 0, 1.0,
                        null, "turn-2", "p1", "review", 3, 2, 100, "ok"));

        UsageDtos.Analysis a = UsageAnalysis.analyze(records, List.of(), 0, look);

        // One row per agent (its replies added up), one per task (its rounds added up).
        assertThat(a.top()).extracting(UsageDtos.Spend::kind).containsExactly("agent", "task");
        assertThat(a.top()).extracting(UsageDtos.Spend::messageId).containsExactly(null, null);
        assertThat(a.top().get(0)).satisfies(s -> {
            assertThat(s.agentId()).isEqualTo("a1");
            assertThat(s.costUsd()).isEqualTo(41.5); // m1, m2 and m3 together
            // m1's size and m3's stop are both part of the agent's total now.
            assertThat(s.reasons()).containsExactly("many_calls", "big_context", "stopped");
        });
        assertThat(a.top().get(1)).satisfies(s -> {
            assertThat(s.taskId()).isEqualTo("t1");
            assertThat(s.costUsd()).isEqualTo(3.0); // turn-1 and turn-2 added up
            assertThat(s.step()).isNull();          // no single round to point at
        });
        assertThat(a.insights()).extracting(UsageDtos.Insight::code).startsWith("many_calls")
                .contains("pricey_simple", "stopped");
        UsageDtos.Insight pricey = a.insights().stream().filter(i -> i.code().equals("pricey_simple")).findFirst().orElseThrow();
        assertThat(pricey.savingUsd()).isEqualTo(0.8); // 1.0 on opus, 0.2 on the standard model
        assertThat(pricey.detail()).isEqualTo("sonnet");
        assertThat(a.byProject()).singleElement().satisfies(p -> assertThat(p.label()).isEqualTo("项目一"));
        assertThat(a.metrics().replies()).isEqualTo(3);
        assertThat(a.metrics().tasks()).isEqualTo(1);
    }

    @Test
    void exportCellsAreQuotedAndCantRunAsFormulas() {
        assertThat(TokenUsageService.csvCell("a,b")).isEqualTo("\"a,b\"");
        assertThat(TokenUsageService.csvCell("=SUM(A1)")).isEqualTo("'=SUM(A1)");
        assertThat(TokenUsageService.csvCell("-0.5")).isEqualTo("-0.5");
    }

    private static UsageRecord taskRun(String task, double cost) {
        return new UsageRecord("r-" + task, T, "ada", "task", "a1", task, null, "claude", "sonnet", 1, 1, 0, 0, 1, 0, 0, cost,
                null, "turn-" + task, null, "develop", 3, 2, 100, "ok");
    }

    @Test
    void aTaskIsOnlyDearAgainstItsOwnKindAndOldRecordsArentSimpleReplies() {
        // Five general tasks at $0.2 and five coding tasks at $10: coding isn't "costly", it's coding.
        List<UsageRecord> records = new java.util.ArrayList<>();
        for (int i = 0; i < 5; i++) {
            records.add(taskRun("g" + i, 0.2));
            records.add(taskRun("c" + i, 10));
        }
        records.add(taskRun("c9", 60)); // …but one coding task at six times the others is
        // A reply kept before tools were counted (outcome null): its 0 calls mean "unknown", not "simple".
        records.add(new UsageRecord("old", T, "ada", "chat", "a1", null, "s1", "claude", "opus", 10, 1000, 0, 0, 500, 0, 0,
                3.0, null));

        UsageDtos.Analysis a = UsageAnalysis.analyze(records, List.of(), 0, look);

        UsageDtos.Insight costly = a.insights().stream().filter(i -> i.code().equals("costly_tasks")).findFirst().orElseThrow();
        assertThat(costly.count()).isEqualTo(1);
        assertThat(costly.detail()).isEqualTo("任务 c9");
        assertThat(a.insights()).extracting(UsageDtos.Insight::code).doesNotContain("pricey_simple");
    }

    @Test
    void theCompanyViewHasARowPerPersonDearestFirst() {
        UsageRecord bob = new UsageRecord("b1", T, "bob", "chat", "a2", null, "s2", "claude", "sonnet", 1, 1, 0, 0, 1, 0, 0,
                0.5, null, "mb", null, null, 1, 0, 10, "ok");
        List<UsageRecord> records = List.of(reply("m1", "opus", 40.0, 300, 280, 600_000, 50_000, "ok"), bob);
        UsageRecord before = new UsageRecord("old", T.minusSeconds(86400 * 40), "ada", "chat", "a1", null, "s1", "claude",
                "opus", 1, 1, 0, 0, 1, 0, 0, 10.0, null);

        List<UsageDtos.Person> people = UsageAnalysis.analyze(records, List.of(before), 0, look, true).people();

        assertThat(people).extracting(UsageDtos.Person::user).containsExactly("ada", "bob");
        assertThat(people.get(0).previousUsd()).isEqualTo(10.0);
        assertThat(people.get(0).heavy()).isEqualTo(1);
        assertThat(people.get(0).advancedShare()).isEqualTo(1.0);
        assertThat(people.get(0).topAgent()).isEqualTo("开发");
        assertThat(UsageAnalysis.analyze(records, List.of(), 0, look).people()).isEmpty();
    }
}
