package com.superagent.storage.jdbc;

import com.superagent.core.asset.AssetItem;
import com.superagent.core.asset.AssetKind;
import com.superagent.core.asset.AssetLayer;
import com.superagent.core.asset.AssetStatus;
import com.superagent.core.asset.AssetStore;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.List;
import java.util.Optional;

/** {@link AssetStore} on PostgreSQL. */
public class PgAssetStore implements AssetStore {

    private final JdbcTemplate jdbc;

    public PgAssetStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    private static final String UPSERT = """
            INSERT INTO asset_item (company_id, id, kind, source_id, title, layer, project_id, owner_user_id,
              steward_user_id, status, source_updated_at, extra_json, use_count, last_used_at, created_at, updated_at)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT (company_id, kind, source_id) DO UPDATE SET
              title = EXCLUDED.title,
              layer = EXCLUDED.layer,
              project_id = EXCLUDED.project_id,
              owner_user_id = EXCLUDED.owner_user_id,
              steward_user_id = EXCLUDED.steward_user_id,
              status = EXCLUDED.status,
              source_updated_at = EXCLUDED.source_updated_at,
              extra_json = EXCLUDED.extra_json,
              updated_at = EXCLUDED.updated_at
            """;

    private final RowMapper<AssetItem> mapper = (rs, n) -> new AssetItem(
            rs.getString("id"),
            AssetKind.valueOf(rs.getString("kind")),
            rs.getString("source_id"),
            rs.getString("title"),
            AssetLayer.valueOf(rs.getString("layer")),
            emptyToNull(rs.getString("project_id")),
            emptyToNull(rs.getString("owner_user_id")),
            emptyToNull(rs.getString("steward_user_id")),
            AssetStatus.valueOf(rs.getString("status")),
            PgTime.instant(rs, "source_updated_at"),
            rs.getString("extra_json"),
            rs.getInt("use_count"),
            PgTime.instant(rs, "last_used_at"),
            PgTime.instant(rs, "created_at"),
            PgTime.instant(rs, "updated_at"));

    @Override
    public void save(AssetItem item) {
        jdbc.update(UPSERT, args(item));
    }

    @Override
    public void saveAll(List<AssetItem> items) {
        if (items == null || items.isEmpty()) {
            return;
        }
        jdbc.batchUpdate(UPSERT, items, 200, (ps, item) -> bind(ps, item));
    }

    private Object[] args(AssetItem item) {
        return new Object[] {
                TenantSchema.company(), item.id(), item.kind().name(), item.sourceId(), item.title(),
                item.layer().name(), item.projectId(), item.ownerUserId(), item.stewardUserId(), item.status().name(),
                PgTime.ts(item.sourceUpdatedAt()), item.extraJson(), item.useCount(), PgTime.ts(item.lastUsedAt()),
                PgTime.ts(item.createdAt()), PgTime.ts(item.updatedAt())
        };
    }

    private void bind(PreparedStatement ps, AssetItem item) throws SQLException {
        Object[] values = args(item);
        for (int i = 0; i < values.length; i++) {
            ps.setObject(i + 1, values[i]);
        }
    }

    @Override
    public Optional<AssetItem> find(String id) {
        return jdbc.query("SELECT * FROM asset_item WHERE company_id = ? AND id = ?", mapper,
                TenantSchema.company(), id).stream().findFirst();
    }

    @Override
    public Optional<AssetItem> findBySource(AssetKind kind, String sourceId) {
        return jdbc.query("SELECT * FROM asset_item WHERE company_id = ? AND kind = ? AND source_id = ?", mapper,
                TenantSchema.company(), kind.name(), sourceId).stream().findFirst();
    }

    @Override
    public List<AssetItem> list() {
        return jdbc.query("SELECT * FROM asset_item WHERE company_id = ? ORDER BY updated_at DESC, id", mapper,
                TenantSchema.company());
    }

    @Override
    public List<AssetItem> list(AssetKind kind) {
        return jdbc.query("SELECT * FROM asset_item WHERE company_id = ? AND kind = ? ORDER BY updated_at DESC, id",
                mapper, TenantSchema.company(), kind.name());
    }

    private static String emptyToNull(String value) {
        return value == null || value.isEmpty() ? null : value;
    }
}
