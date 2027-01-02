package com.superagent.core.asset;

import java.util.List;
import java.util.Optional;

/** Ledger rows of the current company. */
public interface AssetStore {

    void save(AssetItem item);

    /** Upserts every row. */
    void saveAll(List<AssetItem> items);

    Optional<AssetItem> find(String id);

    Optional<AssetItem> findBySource(AssetKind kind, String sourceId);

    List<AssetItem> list();

    List<AssetItem> list(AssetKind kind);

    /** Rows matching {@code query}, newest first. */
    List<AssetItem> list(AssetQuery query);

    long count(AssetQuery query);

    List<AssetItem> page(AssetQuery query, int offset, int limit);

    /** The rows {@link #list(AssetQuery)} would return, counted. */
    AssetTotals totals(AssetQuery query);
}
