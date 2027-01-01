package com.superagent.api.asset;

import java.time.Instant;
import java.util.Map;

/** One asset ledger row as the page shows it. */
public record AssetDto(
        String id,
        String kind,
        String sourceId,
        String title,
        String layer,
        String projectId,
        String projectName,
        String ownerUserId,
        String status,
        Instant sourceUpdatedAt,
        Instant updatedAt,
        Map<String, Object> extra,
        boolean contentAllowed,
        String openView,
        String openId) {
}
