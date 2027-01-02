package com.superagent.storage.jdbc;

import com.superagent.core.asset.AssetSyncState;
import com.superagent.core.asset.AssetSyncStore;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Instant;
import java.util.Optional;

/** {@link AssetSyncStore} on PostgreSQL. */
public class PgAssetSyncStore implements AssetSyncStore {

    private final JdbcTemplate jdbc;

    public PgAssetSyncStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public Optional<AssetSyncState> get() {
        return jdbc.query("SELECT last_full_at, last_reconcile_at, last_error FROM asset_sync_state WHERE company_id = ?",
                (rs, n) -> new AssetSyncState(PgTime.instant(rs, "last_full_at"), PgTime.instant(rs, "last_reconcile_at"),
                        rs.getString("last_error")),
                TenantSchema.company()).stream().findFirst();
    }

    @Override
    public void save(AssetSyncState state) {
        jdbc.update("""
                INSERT INTO asset_sync_state (company_id, last_full_at, last_reconcile_at, last_error)
                VALUES (?, ?, ?, ?)
                ON CONFLICT (company_id) DO UPDATE SET
                  last_full_at = EXCLUDED.last_full_at,
                  last_reconcile_at = EXCLUDED.last_reconcile_at,
                  last_error = EXCLUDED.last_error
                """,
                TenantSchema.company(), PgTime.ts(state.lastFullAt()), PgTime.ts(state.lastReconcileAt()),
                state.lastError());
    }

    /** One statement, so a success another router commits meanwhile is seen by the condition and wins. */
    @Override
    public boolean saveFailure(Instant basis, String error) {
        return jdbc.update("""
                INSERT INTO asset_sync_state (company_id, last_error) VALUES (?, ?)
                ON CONFLICT (company_id) DO UPDATE SET last_error = EXCLUDED.last_error
                WHERE asset_sync_state.last_reconcile_at IS NOT DISTINCT FROM ?
                """, TenantSchema.company(), error, PgTime.ts(basis)) > 0;
    }
}
