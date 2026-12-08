package com.superagent.storage.jdbc;

import com.superagent.core.task.TaskNoteStore;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/** JDBC task notes on MySQL: one row per task and note name. */
public class JdbcTaskNoteStore implements TaskNoteStore {

    static final String MYSQL_DDL = """
            CREATE TABLE IF NOT EXISTS task_note (
              company_id VARCHAR(64)  NOT NULL,
              task_id    VARCHAR(64)  NOT NULL,
              name       VARCHAR(128) NOT NULL,
              content    MEDIUMTEXT   NOT NULL,
              created_at DATETIME(3)  NOT NULL,
              updated_at DATETIME(3)  NOT NULL,
              PRIMARY KEY (company_id, task_id, name)
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
            """;

    private final JdbcTemplate jdbc;

    public JdbcTaskNoteStore(JdbcTemplate jdbc, String ddl) {
        this.jdbc = jdbc;
        TenantSchema.create(jdbc, ddl);
    }

    @Override
    public void put(String taskId, String name, String content) {
        Timestamp now = Timestamp.from(Instant.now());
        jdbc.update("INSERT INTO task_note (company_id, task_id, name, content, created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?) "
                        + "ON DUPLICATE KEY UPDATE content = VALUES(content), updated_at = VALUES(updated_at)",
                TenantSchema.company(), taskId, name, content, now, now);
    }

    @Override
    public Map<String, String> notes(String taskId) {
        Map<String, String> out = new LinkedHashMap<>();
        jdbc.query("SELECT name, content FROM task_note WHERE company_id = ? AND task_id = ? ORDER BY created_at, name",
                rs -> {
                    out.put(rs.getString(1), rs.getString(2));
                }, TenantSchema.company(), taskId);
        return out;
    }
}
