package com.superagent.storage.jdbc;

import com.superagent.core.tenant.TenantContext;
import com.superagent.core.worker.WorkerPreferenceStore;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.Optional;

/** Employees' preferred Workers in MySQL, per company. */
public class JdbcWorkerPreferenceStore implements WorkerPreferenceStore {

    public static final String MYSQL_DDL = """
            CREATE TABLE IF NOT EXISTS worker_preference (
              company_id   VARCHAR(64)  NOT NULL,
              user_id      VARCHAR(128) NOT NULL,
              run_on       VARCHAR(16)  NOT NULL,
              worker_id    VARCHAR(64)  NOT NULL,
              last_run_at  DATETIME(3),
              PRIMARY KEY (company_id, user_id, run_on)
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
            """;

    private final JdbcTemplate jdbc;

    public JdbcWorkerPreferenceStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
        jdbc.execute(MYSQL_DDL);
    }

    @Override
    public Optional<String> find(String userId, String runOn) {
        return jdbc.query("SELECT worker_id FROM worker_preference WHERE company_id = ? AND user_id = ? AND run_on = ?",
                (rs, n) -> rs.getString(1), TenantContext.require(), userId, runOn).stream().findFirst();
    }

    @Override
    public void save(String userId, String runOn, String workerId, Instant at) {
        String company = TenantContext.require();
        Timestamp when = Timestamp.from(at);
        int updated = jdbc.update("UPDATE worker_preference SET worker_id = ?, last_run_at = ? WHERE company_id = ? "
                + "AND user_id = ? AND run_on = ?", workerId, when, company, userId, runOn);
        if (updated == 0) {
            try {
                jdbc.update("INSERT INTO worker_preference (company_id, user_id, run_on, worker_id, last_run_at) "
                        + "VALUES (?, ?, ?, ?, ?)", company, userId, runOn, workerId, when);
            } catch (org.springframework.dao.DuplicateKeyException raced) { // saved at the same moment: last one wins
                jdbc.update("UPDATE worker_preference SET worker_id = ?, last_run_at = ? WHERE company_id = ? "
                        + "AND user_id = ? AND run_on = ?", workerId, when, company, userId, runOn);
            }
        }
    }
}
