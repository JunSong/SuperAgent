package com.superagent.storage.jdbc;

import com.superagent.core.task.TaskPhaseStore;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;

/**
 * JDBC {@link TaskPhaseStore} shared by MySQL and ClickHouse, mirroring
 * {@link AbstractJdbcTaskStore}: one row per task holding the phase array JSON.
 * Backends differ only in {@link #save} and whether reads need {@code FINAL}.
 */
abstract class AbstractJdbcTaskPhaseStore implements TaskPhaseStore {

    protected final JdbcTemplate jdbc;

    protected AbstractJdbcTaskPhaseStore(JdbcTemplate jdbc, List<String> schemaDdl) {
        this.jdbc = jdbc;
        for (String ddl : schemaDdl) {
            TenantSchema.create(jdbc, ddl);
        }
        // Tables created before per-file diffs moved out of phases_json.
        ensureColumn("task_phase", "diffs_json", "MEDIUMTEXT");
    }

    /** Adds a column to an already-created table idempotently (MySQL has no ADD COLUMN IF NOT EXISTS). */
    private void ensureColumn(String table, String column, String type) {
        try {
            Integer present = jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.columns "
                            + "WHERE table_schema = SCHEMA() AND LOWER(table_name) = LOWER(?) AND LOWER(column_name) = LOWER(?)",
                    Integer.class, table, column);
            if (present == null || present == 0) {
                jdbc.execute("ALTER TABLE " + table + " ADD COLUMN " + column + " " + type);
            }
        } catch (RuntimeException ignored) {
            // not MySQL, or no rights to alter: reads and writes below already tolerate a missing column
        }
    }

    /** "" for MySQL, " FINAL" for ClickHouse. */
    protected abstract String phaseFinal();

    @Override
    public Optional<String> findPhasesJson(String taskId) {
        return jdbc.query("SELECT phases_json FROM task_phase" + phaseFinal() + " WHERE company_id = ? AND task_id = ?",
                        (rs, n) -> rs.getString("phases_json"), TenantSchema.company(), taskId)
                .stream().findFirst();
    }

    @Override
    public Optional<String> findDiffsJson(String taskId) {
        return jdbc.query("SELECT diffs_json FROM task_phase" + phaseFinal() + " WHERE company_id = ? AND task_id = ?",
                        (rs, n) -> rs.getString("diffs_json"), TenantSchema.company(), taskId)
                .stream().filter(java.util.Objects::nonNull).findFirst();
    }

    protected static LocalDateTime nowUtc() {
        return LocalDateTime.ofInstant(Instant.now(), ZoneOffset.UTC);
    }
}
