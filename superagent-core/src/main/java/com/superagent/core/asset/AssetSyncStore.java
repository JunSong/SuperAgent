package com.superagent.core.asset;

import java.time.Instant;
import java.util.Optional;

/** One sync-state row per company. */
public interface AssetSyncStore {

    Optional<AssetSyncState> get();

    void save(AssetSyncState state);

    /**
     * Records that a check failed, keeping the last success times. {@code basis} is the {@code lastReconcileAt} that
     * check started from: when another check has succeeded since, the failure is out of date and nothing is written.
     *
     * @return whether the failure was recorded
     */
    boolean saveFailure(Instant basis, String error);
}
