package com.superagent.core.advancement;

import java.time.Instant;

/** One thing advancement did (or decided not to do) about a work item: kept as a log, never changed. */
public record AdvancementRun(
        String id,
        WorkItemType type,
        String refId,
        String owner,
        WaitKind waitKind,
        AdvanceAction action,
        String reason,
        String detail,
        Instant at) {
}
