package com.superagent.storage.jdbc;

import com.superagent.core.settings.SettingsChangeLog;
import com.superagent.core.settings.SettingsChangeLogStore;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;

/** Per-company log of admin configuration changes in MySQL. */
public class MysqlSettingsChangeLogStore implements SettingsChangeLogStore {

    private final JdbcTemplate jdbc;

    public MysqlSettingsChangeLogStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
        TenantSchema.create(jdbc, """
                CREATE TABLE IF NOT EXISTS settings_change_log (
                  company_id VARCHAR(64)  NOT NULL,
                  id         VARCHAR(64)  NOT NULL,
                  actor      VARCHAR(190) NOT NULL,
                  area       VARCHAR(64)  NOT NULL,
                  field_name VARCHAR(128) NOT NULL,
                  old_value  VARCHAR(512),
                  new_value  VARCHAR(512),
                  changed_at DATETIME(3)  NOT NULL,
                  PRIMARY KEY (company_id, id),
                  KEY idx_settings_change_time (company_id, changed_at)
                ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
                """);
    }

    @Override
    public void append(SettingsChangeLog entry) {
        jdbc.update("INSERT INTO settings_change_log (company_id, id, actor, area, field_name, old_value, new_value, changed_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
                TenantSchema.company(), entry.id(), entry.actor(), entry.area(), entry.field(), entry.oldValue(),
                entry.newValue(), LocalDateTime.ofInstant(entry.changedAt(), ZoneOffset.UTC));
    }

    @Override
    public List<SettingsChangeLog> listRecent(String area, int limit) {
        return jdbc.query("SELECT * FROM settings_change_log WHERE company_id = ? AND ( ? IS NULL OR area = ? ) "
                        + "ORDER BY changed_at DESC, id DESC LIMIT ?",
                (rs, n) -> new SettingsChangeLog(
                        rs.getString("id"), rs.getString("actor"), rs.getString("area"), rs.getString("field_name"),
                        rs.getString("old_value"), rs.getString("new_value"),
                        rs.getTimestamp("changed_at") == null ? null
                                : rs.getTimestamp("changed_at").toLocalDateTime().toInstant(ZoneOffset.UTC)),
                TenantSchema.company(), area, area, Math.max(1, limit));
    }
}
