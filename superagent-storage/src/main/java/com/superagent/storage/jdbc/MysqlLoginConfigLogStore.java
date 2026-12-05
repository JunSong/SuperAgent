package com.superagent.storage.jdbc;

import com.superagent.core.verification.LoginConfigLog;
import com.superagent.core.verification.LoginConfigLogStore;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;

/** Per-company audit log for login configuration changes in MySQL. */
public class MysqlLoginConfigLogStore implements LoginConfigLogStore {

    private final JdbcTemplate jdbc;

    public MysqlLoginConfigLogStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
        TenantSchema.create(jdbc, """
                CREATE TABLE IF NOT EXISTS login_config_log (
                  company_id VARCHAR(64)  NOT NULL,
                  id         VARCHAR(64)  NOT NULL,
                  actor      VARCHAR(190) NOT NULL,
                  field_name VARCHAR(128) NOT NULL,
                  old_value  VARCHAR(512),
                  new_value  VARCHAR(512),
                  changed_at DATETIME(3)  NOT NULL,
                  PRIMARY KEY (company_id, id),
                  KEY idx_login_cfg_log_time (company_id, changed_at)
                ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
                """);
    }

    @Override
    public void append(LoginConfigLog entry) {
        jdbc.update("INSERT INTO login_config_log (company_id, id, actor, field_name, old_value, new_value, changed_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?)",
                TenantSchema.company(), entry.id(), entry.actor(), entry.field(), entry.oldValue(), entry.newValue(),
                LocalDateTime.ofInstant(entry.changedAt(), ZoneOffset.UTC));
    }

    @Override
    public List<LoginConfigLog> listRecent(int limit) {
        return jdbc.query("SELECT * FROM login_config_log WHERE company_id = ? ORDER BY changed_at DESC, id DESC LIMIT ?",
                (rs, n) -> new LoginConfigLog(
                        rs.getString("id"),
                        rs.getString("actor"),
                        rs.getString("field_name"),
                        rs.getString("old_value"),
                        rs.getString("new_value"),
                        instant(rs.getTimestamp("changed_at"))),
                TenantSchema.company(), Math.max(1, limit));
    }

    private static Instant instant(Timestamp t) {
        return t == null ? null : t.toLocalDateTime().toInstant(ZoneOffset.UTC);
    }
}
