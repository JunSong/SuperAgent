package com.superagent.core.asset;

import java.util.Optional;

/** One sync-state row per company. */
public interface AssetSyncStore {

    Optional<AssetSyncState> get();

    void save(AssetSyncState state);
}
