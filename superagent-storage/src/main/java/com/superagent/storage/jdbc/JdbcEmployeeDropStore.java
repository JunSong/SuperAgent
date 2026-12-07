package com.superagent.storage.jdbc;

import com.superagent.core.worker.EmployeeDropStore;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;

/** JDBC departed employees on MySQL: one row per employee, the latest time they left. */
public class JdbcEmployeeDropStore implements EmployeeDropStore {

    static final String MYSQL_DDL = """
            CREATE TABLE IF NOT EXISTS employee_drop (
              company_id VARCHAR(64)  NOT NULL,
              user_id    VARCHAR(128) NOT NULL,
              left_at    DATETIME(3)  NOT NULL,
              PRIMARY KEY (company_id, user_id),
              KEY idx_employee_drop_left (company_id, left_at)
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
            """;

    private final JdbcTemplate jdbc;

    public JdbcEmployeeDropStore(JdbcTemplate jdbc, String ddl) {
        this.jdbc = jdbc;
        TenantSchema.create(jdbc, ddl);
    }

    @Override
    public void add(String userId, Instant at) {
        jdbc.update("INSERT INTO employee_drop (company_id, user_id, left_at) VALUES (?, ?, ?) "
                + "ON DUPLICATE KEY UPDATE left_at = VALUES(left_at)", TenantSchema.company(), userId, Timestamp.from(at));
    }

    @Override
    public List<String> since(Instant from) {
        return jdbc.queryForList("SELECT user_id FROM employee_drop WHERE company_id = ? AND left_at >= ? ORDER BY left_at",
                String.class, TenantSchema.company(), Timestamp.from(from));
    }
}
