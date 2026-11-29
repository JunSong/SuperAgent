package com.superagent.cost.usage;

import com.superagent.core.usage.UsageRecord;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** Running totals booked as turns become per-turn figures; anything else is left alone. */
class CumulativeUsageRepairTest {

    private static final Instant T = Instant.parse("2026-11-19T00:00:00Z");

    private static UsageRecord row(String id, int minute, String session, long read, long out, double cost, long context) {
        return new UsageRecord(id, T.plusSeconds(60L * minute), "alice", "chat", "a1", null, session, "claude", "opus",
                10, read, 0, 0, out, 0, context, cost, cost);
    }

    @Test
    void runningTotalsBecomeEachTurnsShareAndAFreshStartOrAMeasuredTurnStaysAsIs() {
        List<UsageRecord> fixed = CumulativeUsageRepair.perTurn(List.of(
                row("1", 0, "s", 100, 10, 1.0, 0),
                row("2", 1, "s", 250, 25, 2.5, 0),   // totals: this turn used 150 / 15 / 1.5
                row("3", 2, "s", 40, 5, 0.3, 0),     // the CLI started over: a real turn
                row("4", 3, "s", 90, 9, 0.7, 0),     // totals again from there
                row("5", 4, "s", 500, 50, 5.0, 900), // written by the fixed version (it has a context figure)
                row("6", 0, "other", 100, 10, 1.0, 0)));

        assertThat(fixed).extracting(UsageRecord::id).containsExactly("2", "4");
        UsageRecord two = fixed.get(0);
        assertThat(two.cacheRead()).isEqualTo(150);
        assertThat(two.output()).isEqualTo(15);
        assertThat(two.input()).isZero();
        assertThat(two.costUsd()).isEqualTo(1.5);
        assertThat(fixed.get(1).cacheRead()).isEqualTo(50);
    }
}
