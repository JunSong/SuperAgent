package com.superagent.storage.jdbc;

import com.superagent.core.worker.WorkerBindingStore;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.Optional;

/**
 * JDBC binding codes on MySQL. Made in the current company (fail-closed); found by its hash alone, as a Worker's
 * credential is (a connecting Worker has no company yet): the row says whose it is. Expired codes go when the next
 * one is made.
 */
public class JdbcWorkerBindingStore implements WorkerBindingStore {

    static final String MYSQL_DDL = """
            CREATE TABLE IF NOT EXISTS worker_binding_code (
              code_hash   CHAR(64)     NOT NULL PRIMARY KEY,
              company_id  VARCHAR(64)  NOT NULL,
              user_id     VARCHAR(128) NOT NULL,
              expires_at  DATETIME(3)  NOT NULL
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
            """;

    private final JdbcTemplate jdbc;

    public JdbcWorkerBindingStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
        jdbc.execute(MYSQL_DDL);
    }

    @Override
    public void add(String codeHash, String userId, Instant expiresAt) {
        jdbc.update("DELETE FROM worker_binding_code WHERE expires_at < ?", Timestamp.from(Instant.now()));
        jdbc.update("INSERT INTO worker_binding_code (code_hash, company_id, user_id, expires_at) VALUES (?, ?, ?, ?)",
                codeHash, TenantSchema.company(), userId, Timestamp.from(expiresAt));
    }

    @Override
    public Optional<Binding> find(String codeHash, Instant now) {
        return jdbc.query("SELECT company_id, user_id, expires_at FROM worker_binding_code WHERE code_hash = ? AND expires_at >= ?",
                (rs, i) -> new Binding(rs.getString(1), rs.getString(2), rs.getTimestamp(3).toInstant()),
                codeHash, Timestamp.from(now)).stream().findFirst();
    }

    @Override
    public boolean take(String codeHash) {
        return jdbc.update("DELETE FROM worker_binding_code WHERE code_hash = ?", codeHash) == 1;
    }
}
