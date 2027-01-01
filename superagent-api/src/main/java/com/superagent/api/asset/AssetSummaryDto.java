package com.superagent.api.asset;

import java.time.Instant;
import java.util.Map;

/** Counts the asset page shows above the list. */
public record AssetSummaryDto(
        long total,
        long orphan,
        Map<String, Long> byKind,
        Map<String, Long> byLayer,
        Instant lastReconcileAt,
        String lastError,
        boolean admin) {
}
