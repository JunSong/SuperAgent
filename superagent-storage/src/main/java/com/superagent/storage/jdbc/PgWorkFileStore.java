package com.superagent.storage.jdbc;

import com.superagent.core.file.WorkFile;
import com.superagent.core.file.WorkFileKind;
import com.superagent.core.file.WorkFileStore;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Work files: {@code work_file} (one row per file, replaced on every change) and {@code work_file_ref} (which chat
 * reply produced which file). Absent values are stored as "" so the columns stay plain strings.
 */
public class PgWorkFileStore implements WorkFileStore {

    private static final String COLUMNS = "(company_id, id, name, kind, mime_type, size, storage, location, owner, agent_id, "
            + "task_id, origin, deleted, created_at, updated_at, tags, tag_state, deleted_at)";
    private static final String VALUES = "(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";

    private final JdbcTemplate jdbc;

    public PgWorkFileStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    private final RowMapper<WorkFile> mapper = (rs, i) -> new WorkFile(
            rs.getString("id"), rs.getString("name"), WorkFileKind.parse(rs.getString("kind")),
            emptyToNull(rs.getString("mime_type")), rs.getLong("size"), rs.getString("storage"),
            emptyToNull(rs.getString("location")), rs.getString("owner"), emptyToNull(rs.getString("agent_id")),
            emptyToNull(rs.getString("task_id")), rs.getString("origin"), rs.getBoolean("deleted"),
            PgTime.instant(rs, "created_at"), PgTime.instant(rs, "updated_at"), splitTags(rs.getString("tags")),
            nz(rs.getString("tag_state")), PgTime.instant(rs, "deleted_at"));

    @Override
    public void save(WorkFile f) {
        jdbc.update("INSERT INTO work_file " + COLUMNS + " VALUES " + VALUES + " ON CONFLICT (company_id, id) DO UPDATE SET"
                        + " name = EXCLUDED.name, kind = EXCLUDED.kind, mime_type = EXCLUDED.mime_type, size = EXCLUDED.size,"
                        + " storage = EXCLUDED.storage, location = EXCLUDED.location, owner = EXCLUDED.owner,"
                        + " agent_id = EXCLUDED.agent_id, task_id = EXCLUDED.task_id, origin = EXCLUDED.origin,"
                        + " deleted = EXCLUDED.deleted, created_at = EXCLUDED.created_at, updated_at = EXCLUDED.updated_at,"
                        + " tags = EXCLUDED.tags, tag_state = EXCLUDED.tag_state, deleted_at = EXCLUDED.deleted_at",
                TenantSchema.company(), f.id(), f.name(), f.kind().name().toLowerCase(), nz(f.mimeType()), f.size(), f.storage(),
                nz(f.location()), f.owner(), nz(f.agentId()), nz(f.taskId()), f.origin(), f.deleted(),
                PgTime.ts(f.createdAt()), PgTime.ts(f.updatedAt()), String.join("\n", f.tags()), f.tagState(),
                PgTime.ts(f.deletedAt()));
    }

    @Override
    public Map<String, Long> countByStorage() {
        Map<String, Long> out = new LinkedHashMap<>();
        jdbc.query("SELECT storage, COUNT(*) AS n FROM work_file WHERE company_id = ? AND NOT deleted GROUP BY storage",
                rs -> { out.put(rs.getString("storage"), rs.getLong("n")); }, TenantSchema.company());
        return out;
    }

    @Override
    public long storedBytes() {
        Long n = jdbc.queryForObject("SELECT COALESCE(SUM(size), 0) FROM work_file WHERE company_id = ? AND NOT deleted "
                + "AND storage <> ?", Long.class, TenantSchema.company(), WorkFile.LINK);
        return n == null ? 0 : n;
    }

    @Override
    public List<WorkFile> listDeleted() {
        return jdbc.query("SELECT * FROM work_file WHERE company_id = ? AND deleted "
                + "ORDER BY deleted_at DESC NULLS LAST, updated_at DESC", mapper, TenantSchema.company());
    }

    @Override
    public List<WorkFile> listByStorage(String storage) {
        return jdbc.query("SELECT * FROM work_file WHERE company_id = ? AND storage = ? ORDER BY created_at",
                mapper, TenantSchema.company(), storage);
    }

    @Override
    public void remove(String id) {
        jdbc.update("DELETE FROM work_file WHERE company_id = ? AND id = ?", TenantSchema.company(), id);
        jdbc.update("DELETE FROM work_file_ref WHERE company_id = ? AND file_id = ?", TenantSchema.company(), id);
        jdbc.update("DELETE FROM file_placement WHERE company_id = ? AND file_id = ?", TenantSchema.company(), id);
    }

    @Override
    public Map<String, StorageUse> storageUse() {
        Map<String, StorageUse> out = new LinkedHashMap<>();
        jdbc.query("SELECT storage,"
                        + " COUNT(*) FILTER (WHERE NOT deleted) AS live_files,"
                        + " COALESCE(SUM(size) FILTER (WHERE NOT deleted AND storage <> '" + WorkFile.LINK + "'), 0) AS live_bytes,"
                        + " COUNT(*) FILTER (WHERE deleted) AS trash_files,"
                        + " COALESCE(SUM(size) FILTER (WHERE deleted AND storage <> '" + WorkFile.LINK + "'), 0) AS trash_bytes"
                        + " FROM work_file WHERE company_id = ? GROUP BY storage",
                rs -> {
                    String storage = rs.getString("storage");
                    out.put(storage, new StorageUse(storage, rs.getLong("live_files"), rs.getLong("live_bytes"),
                            rs.getLong("trash_files"), rs.getLong("trash_bytes")));
                }, TenantSchema.company());
        return out;
    }

    @Override
    public java.util.Set<String> modalitiesOfTask(String taskId) {
        if (taskId == null || taskId.isBlank()) {
            return java.util.Set.of();
        }
        java.util.Set<String> out = new java.util.LinkedHashSet<>();
        jdbc.query("SELECT DISTINCT mime_type FROM work_file WHERE company_id = ? AND task_id = ? AND NOT deleted",
                rs -> {
                    String mime = rs.getString(1) == null ? "" : rs.getString(1).toLowerCase(java.util.Locale.ROOT);
                    if (mime.startsWith("image/")) {
                        out.add("vision");
                    } else if (mime.startsWith("audio/")) {
                        out.add("audio");
                    } else if (mime.startsWith("video/")) {
                        out.add("video");
                    } else {
                        out.add("text");
                    }
                }, TenantSchema.company(), taskId);
        return out;
    }

    @Override
    public List<WorkFile> untagged(int limit) {
        return jdbc.query("SELECT * FROM work_file WHERE company_id = ? AND NOT deleted AND tag_state = '' "
                + "ORDER BY created_at LIMIT " + Math.max(1, limit), mapper, TenantSchema.company());
    }

    /** Tags are stored newline-separated (a tag never contains one). */
    private static List<String> splitTags(String stored) {
        return stored == null || stored.isEmpty() ? List.of() : List.of(stored.split("\n"));
    }

    @Override
    public Optional<WorkFile> find(String id) {
        return jdbc.query("SELECT * FROM work_file WHERE company_id = ? AND id = ?", mapper,
                TenantSchema.company(), id).stream().findFirst();
    }

    @Override
    public List<WorkFile> listFor(String owner, Collection<String> agentIds) {
        List<Object> args = new ArrayList<>();
        args.add(TenantSchema.company());
        args.add(owner);
        String byAgent = "";
        if (!agentIds.isEmpty()) {
            byAgent = " OR agent_id IN (" + String.join(", ", agentIds.stream().map(a -> "?").toList()) + ")";
            args.addAll(agentIds);
        }
        return jdbc.query("SELECT * FROM work_file WHERE company_id = ? AND NOT deleted AND (owner = ?" + byAgent
                + ") ORDER BY updated_at DESC", mapper, args.toArray());
    }

    @Override
    public List<WorkFile> findAll(Collection<String> ids) {
        return ids.isEmpty() ? List.of() : jdbc.query("SELECT * FROM work_file WHERE company_id = ? AND id = ANY(?)",
                mapper, TenantSchema.company(), ids.toArray(String[]::new));
    }

    @Override
    public List<WorkFile> reachable(String owner, Collection<String> agentIds, Collection<String> fileIds) {
        return jdbc.query("SELECT * FROM work_file WHERE company_id = ? AND (owner = ? OR agent_id = ANY(?) OR id = ANY(?))",
                mapper, TenantSchema.company(), owner, agentIds.toArray(String[]::new), fileIds.toArray(String[]::new));
    }

    @Override
    public List<WorkFile> listAll() {
        return jdbc.query("SELECT * FROM work_file WHERE company_id = ? AND NOT deleted ORDER BY updated_at DESC",
                mapper, TenantSchema.company());
    }

    /** Insert-if-absent, so a reply that revises a file twice keeps its first position in the order. */
    @Override
    public void link(String fileId, String sessionId, String messageId) {
        jdbc.update("INSERT INTO work_file_ref (company_id, file_id, session_id, message_id, created_at) VALUES (?, ?, ?, ?, ?)"
                + " ON CONFLICT DO NOTHING", TenantSchema.company(), fileId, nz(sessionId), messageId, PgTime.ts(Instant.now()));
    }

    @Override
    public Map<String, List<String>> messages(Collection<String> fileIds) {
        Map<String, List<String>> out = new LinkedHashMap<>();
        if (fileIds.isEmpty()) {
            return out;
        }
        List<Object> args = new ArrayList<>();
        args.add(TenantSchema.company());
        args.addAll(fileIds);
        jdbc.query("SELECT file_id, message_id FROM work_file_ref WHERE company_id = ? AND file_id IN ("
                        + String.join(", ", fileIds.stream().map(f -> "?").toList()) + ") ORDER BY created_at",
                rs -> {
                    out.computeIfAbsent(rs.getString("file_id"), k -> new ArrayList<>()).add(rs.getString("message_id"));
                }, args.toArray());
        return out;
    }

    private static String nz(String value) {
        return value == null ? "" : value;
    }

    private static String emptyToNull(String value) {
        return value == null || value.isEmpty() ? null : value;
    }
}
