package com.superagent.assets;

import com.superagent.core.asset.AssetKind;
import com.superagent.core.asset.AssetLayer;
import com.superagent.core.asset.AssetStatus;

import java.time.Instant;

/** A source object projected onto the ledger, before it is written. */
record AssetDraft(
        AssetKind kind,
        String sourceId,
        String title,
        AssetLayer layer,
        String projectId,
        String ownerUserId,
        AssetStatus status,
        Instant sourceUpdatedAt,
        String extraJson) {
}
