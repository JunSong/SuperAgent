package com.superagent.storage.jdbc;

import com.superagent.core.task.TaskTurnRun;
import com.superagent.core.task.TaskTurnRunStore;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import java.sql.Timestamp;
import java.util.Optional;

/** JDBC task turns running on Workers, on MySQL: one row per task while its turn runs. */
public class JdbcTaskTurnRunStore implements TaskTurnRunStore {

    static final String MYSQL_DDL = """
            CREATE TABLE IF NOT EXISTS task_turn_run (
              company_id   VARCHAR(64)  NOT NULL,
              task_id      VARCHAR(64)  NOT NULL,
              message_id   VARCHAR(64)  NOT NULL,
              run_key      VARCHAR(128) NOT NULL,
              worker       VARCHAR(64)  NOT NULL,
              step         VARCHAR(128),
              session_id   VARCHAR(64),
              mcp_hash     CHAR(64),
              gateway_hash CHAR(64),
              started_at   DATETIME(3)  NOT NULL,
              PRIMARY KEY (company_id, task_id),
              KEY idx_task_turn_run_key (company_id, run_key)
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
            """;

    private static final RowMapper<TaskTurnRun> ROW = (rs, i) -> new TaskTurnRun(rs.getString("task_id"),
            rs.getString("message_id"), rs.getString("run_key"), rs.getString("worker"), rs.getString("step"),
            rs.getString("session_id"), rs.getString("mcp_hash"), rs.getString("gateway_hash"),
            rs.getTimestamp("started_at").toInstant());

    private final JdbcTemplate jdbc;

    public JdbcTaskTurnRunStore(JdbcTemplate jdbc, String ddl) {
        this.jdbc = jdbc;
        TenantSchema.create(jdbc, ddl);
    }

    @Override
    public void save(TaskTurnRun r) {
        jdbc.update("INSERT INTO task_turn_run (company_id, task_id, message_id, run_key, worker, step, session_id, mcp_hash, "
                        + "gateway_hash, started_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?) ON DUPLICATE KEY UPDATE "
                        + "message_id = VALUES(message_id), run_key = VALUES(run_key), worker = VALUES(worker), step = VALUES(step), "
                        + "session_id = VALUES(session_id), mcp_hash = VALUES(mcp_hash), gateway_hash = VALUES(gateway_hash), "
                        + "started_at = VALUES(started_at)",
                TenantSchema.company(), r.taskId(), r.messageId(), r.runKey(), r.worker(), r.step(), r.sessionId(),
                r.mcpTokenHash(), r.gatewayTokenHash(), Timestamp.from(r.startedAt()));
    }

    @Override
    public Optional<TaskTurnRun> find(String taskId) {
        return jdbc.query("SELECT * FROM task_turn_run WHERE company_id = ? AND task_id = ?", ROW,
                TenantSchema.company(), taskId).stream().findFirst();
    }

    @Override
    public Optional<TaskTurnRun> findByKey(String runKey) {
        return jdbc.query("SELECT * FROM task_turn_run WHERE company_id = ? AND run_key = ?", ROW,
                TenantSchema.company(), runKey).stream().findFirst();
    }

    @Override
    public void delete(String taskId) {
        jdbc.update("DELETE FROM task_turn_run WHERE company_id = ? AND task_id = ?", TenantSchema.company(), taskId);
    }
}
