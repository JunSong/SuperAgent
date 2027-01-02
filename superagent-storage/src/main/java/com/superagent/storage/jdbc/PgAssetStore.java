package com.superagent.storage.jdbc;

import com.superagent.core.asset.AssetItem;
import com.superagent.core.asset.AssetKind;
import com.superagent.core.asset.AssetLayer;
import com.superagent.core.asset.AssetQuery;
import com.superagent.core.asset.AssetStatus;
import com.superagent.core.asset.AssetStore;
import com.superagent.core.asset.AssetTotals;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** {@link AssetStore} on PostgreSQL. */
public class PgAssetStore implements AssetStore {

    private static final String ORPHAN = "(status = 'ORPHAN' OR COALESCE(extra_json, '') LIKE '%\"orphan\":true%')";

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

    @Override
    public List<AssetItem> list(AssetQuery query) {
        Where where = where(query);
        return jdbc.query("SELECT * FROM asset_item" + where.text + " ORDER BY updated_at DESC, id", mapper,
                where.args.toArray());
    }

    @Override
    public long count(AssetQuery query) {
        Where where = where(query);
        Long n = jdbc.queryForObject("SELECT count(*) FROM asset_item" + where.text, Long.class, where.args.toArray());
        return n == null ? 0 : n;
    }

    @Override
    public List<AssetItem> page(AssetQuery query, int offset, int limit) {
        Where where = where(query);
        where.args.add(Math.max(limit, 0));
        where.args.add(Math.max(offset, 0));
        return jdbc.query("SELECT * FROM asset_item" + where.text + " ORDER BY updated_at DESC, id LIMIT ? OFFSET ?",
                mapper, where.args.toArray());
    }

    @Override
    public AssetTotals totals(AssetQuery query) {
        Where where = where(query);
        Map<AssetKind, Long> byKind = new EnumMap<>(AssetKind.class);
        Map<AssetLayer, Long> byLayer = new EnumMap<>(AssetLayer.class);
        long[] sums = new long[2];
        jdbc.query("SELECT kind, layer, count(*) AS n, count(*) FILTER (WHERE " + ORPHAN + ") AS orphans FROM asset_item"
                + where.text + " GROUP BY kind, layer", rs -> {
            long n = rs.getLong("n");
            byKind.merge(AssetKind.valueOf(rs.getString("kind")), n, Long::sum);
            byLayer.merge(AssetLayer.valueOf(rs.getString("layer")), n, Long::sum);
            sums[0] += n;
            sums[1] += rs.getLong("orphans");
        }, where.args.toArray());
        return new AssetTotals(sums[0], sums[1], byKind, byLayer);
    }

    /** The one condition behind lists, counts, pages and totals, so they always agree. */
    private static Where where(AssetQuery query) {
        StringBuilder text = new StringBuilder(" WHERE company_id = ?");
        List<Object> args = new ArrayList<>();
        args.add(TenantSchema.company());
        if (query != null) {
            if (query.hideRetired()) {
                text.append(" AND status <> 'RETIRED'");
            }
            if (query.kind() != null) {
                text.append(" AND kind = ?");
                args.add(query.kind().name());
            }
            if (query.layer() != null) {
                text.append(" AND layer = ?");
                args.add(query.layer().name());
            }
            if (query.projectId() != null) {
                text.append(" AND project_id = ?");
                args.add(query.projectId());
            }
            if (query.ownerUserId() != null) {
                text.append(" AND owner_user_id = ?");
                args.add(query.ownerUserId());
            }
            if (query.status() == AssetStatus.ORPHAN) {
                text.append(" AND ").append(ORPHAN);
            } else if (query.status() == AssetStatus.ACTIVE) {
                text.append(" AND status = 'ACTIVE' AND NOT ").append(ORPHAN);
            } else if (query.status() != null) {
                text.append(" AND status = ?");
                args.add(query.status().name());
            }
            if (query.titleContains() != null) {
                text.append(" AND title ILIKE ? ESCAPE '!'");
                args.add("%" + query.titleContains().replace("!", "!!").replace("%", "!%").replace("_", "!_") + "%");
            }
            if (query.scope() != null) {
                text.append(" AND ((kind = 'FILE' AND source_id = ANY(?)) OR (kind <> 'FILE' AND id = ANY(?)))");
                args.add(query.scope().fileIds().toArray(String[]::new));
                args.add(query.scope().otherItemIds().toArray(String[]::new));
            }
        }
        return new Where(text.toString(), args);
    }

    private record Where(String text, List<Object> args) {
    }

    private static String emptyToNull(String value) {
        return value == null || value.isEmpty() ? null : value;
    }
}
