package com.superagent.core.asset;

import java.util.List;
import java.util.Optional;

/** Ledger rows of the current company. */
public interface AssetStore {

    void save(AssetItem item);

    /** Upserts every row. Default loops {@link #save}; JDBC batches. */
    default void saveAll(List<AssetItem> items) {
        if (items == null) {
            return;
        }
        for (AssetItem item : items) {
            save(item);
        }
    }

    Optional<AssetItem> find(String id);

    Optional<AssetItem> findBySource(AssetKind kind, String sourceId);

    List<AssetItem> list();

    List<AssetItem> list(AssetKind kind);

    /** Rows matching {@code query}, newest first. Default filters {@link #list()} in memory. */
    default List<AssetItem> list(AssetQuery query) {
        return list().stream().filter(item -> matches(item, query)).toList();
    }

    default long count(AssetQuery query) {
        return list(query).size();
    }

    default List<AssetItem> page(AssetQuery query, int offset, int limit) {
        List<AssetItem> rows = list(query);
        int from = Math.min(Math.max(offset, 0), rows.size());
        int to = Math.min(from + Math.max(limit, 0), rows.size());
        return rows.subList(from, to);
    }

    private static boolean matches(AssetItem item, AssetQuery query) {
        if (query == null) {
            return true;
        }
        if (query.hideRetired() && item.status() == AssetStatus.RETIRED) {
            return false;
        }
        if (query.kind() != null && item.kind() != query.kind()) {
            return false;
        }
        if (query.layer() != null && item.layer() != query.layer()) {
            return false;
        }
        if (query.projectId() != null && !query.projectId().equals(item.projectId())) {
            return false;
        }
        if (query.ownerUserId() != null && !query.ownerUserId().equals(item.ownerUserId())) {
            return false;
        }
        if (query.status() != null && item.status() != query.status()) {
            return false;
        }
        if (query.titleContains() != null) {
            String title = item.title() == null ? "" : item.title().toLowerCase();
            return title.contains(query.titleContains().toLowerCase());
        }
        return true;
    }
}
