package com.superagent.core.asset;

import java.time.Instant;

/** One ledger row: metadata about a source object. The source module keeps the body. */
public record AssetItem(
        String id,
        AssetKind kind,
        String sourceId,
        String title,
        AssetLayer layer,
        String projectId,
        String ownerUserId,
        String stewardUserId,
        AssetStatus status,
        Instant sourceUpdatedAt,
        String extraJson,
        int useCount,
        Instant lastUsedAt,
        Instant createdAt,
        Instant updatedAt) {
}
