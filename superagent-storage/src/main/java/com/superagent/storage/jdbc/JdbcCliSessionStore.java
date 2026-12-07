package com.superagent.storage.jdbc;

import com.superagent.core.chat.CliSessionStore;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.Optional;

/** JDBC CLI session ids on MySQL: one row per session and CLI. */
public class JdbcCliSessionStore implements CliSessionStore {

    static final String MYSQL_DDL = """
            CREATE TABLE IF NOT EXISTS cli_session (
              company_id     VARCHAR(64)  NOT NULL,
              session_id     VARCHAR(64)  NOT NULL,
              cli            VARCHAR(32)  NOT NULL,
              cli_session_id VARCHAR(255) NOT NULL,
              updated_at     DATETIME(3)  NOT NULL,
              PRIMARY KEY (company_id, session_id, cli)
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
            """;

    private final JdbcTemplate jdbc;

    public JdbcCliSessionStore(JdbcTemplate jdbc, String ddl) {
        this.jdbc = jdbc;
        TenantSchema.create(jdbc, ddl);
    }

    @Override
    public Optional<String> find(String sessionId, String cli) {
        return jdbc.query("SELECT cli_session_id FROM cli_session WHERE company_id = ? AND session_id = ? AND cli = ?",
                (rs, n) -> rs.getString(1), TenantSchema.company(), sessionId, cli).stream().findFirst();
    }

    @Override
    public void save(String sessionId, String cli, String cliSessionId) {
        jdbc.update("INSERT INTO cli_session (company_id, session_id, cli, cli_session_id, updated_at) VALUES (?, ?, ?, ?, ?) "
                        + "ON DUPLICATE KEY UPDATE cli_session_id = VALUES(cli_session_id), updated_at = VALUES(updated_at)",
                TenantSchema.company(), sessionId, cli, cliSessionId, Timestamp.from(Instant.now()));
    }
}
