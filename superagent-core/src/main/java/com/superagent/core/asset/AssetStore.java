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
}
