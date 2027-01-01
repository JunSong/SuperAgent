package com.superagent.core.asset;

import java.time.Instant;

/** When this company's ledger was last filled or checked against the sources. */
public record AssetSyncState(
        Instant lastFullAt,
        Instant lastReconcileAt,
        String lastError) {
}
