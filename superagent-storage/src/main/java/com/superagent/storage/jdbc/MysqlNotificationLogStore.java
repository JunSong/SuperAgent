package com.superagent.storage.jdbc;

import com.superagent.core.notify.NotificationLog;
import com.superagent.core.notify.NotificationLogStore;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;

/** MySQL: one row per notification attempt, updated in place as it is sent or fails. */
public class MysqlNotificationLogStore implements NotificationLogStore {

    private final JdbcTemplate jdbc;

    public MysqlNotificationLogStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
        TenantSchema.create(jdbc, """
                CREATE TABLE IF NOT EXISTS notification_log (
                  company_id VARCHAR(64)  NOT NULL,
                  id         VARCHAR(64)  NOT NULL,
                  owner      VARCHAR(128) NOT NULL,
                  channel    VARCHAR(32)  NOT NULL,
                  body       TEXT         NOT NULL,
                  status     VARCHAR(16)  NOT NULL,
                  error      VARCHAR(1000),
                  created_at DATETIME(3)  NOT NULL,
                  sent_at    DATETIME(3),
                  PRIMARY KEY (company_id, id),
                  KEY idx_notification_owner (company_id, owner, created_at)
                ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
                """);
    }

    private final RowMapper<NotificationLog> mapper = (rs, i) -> new NotificationLog(rs.getString("id"),
            rs.getString("owner"), rs.getString("channel"), rs.getString("body"), rs.getString("status"),
            rs.getString("error"), instant(rs, "created_at"), instant(rs, "sent_at"));

    @Override
    public void save(NotificationLog n) {
        jdbc.update("REPLACE INTO notification_log (company_id, id, owner, channel, body, status, error, created_at, sent_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
                TenantSchema.company(), n.id(), n.owner(), n.channel(), n.body(), n.status(), n.error(),
                utc(n.createdAt()), n.sentAt() == null ? null : utc(n.sentAt()));
    }

    @Override
    public List<NotificationLog> recent(String owner, int limit) {
        return jdbc.query("SELECT * FROM notification_log WHERE company_id = ? AND owner = ? ORDER BY created_at DESC LIMIT ?",
                mapper, TenantSchema.company(), owner, limit);
    }

    private static LocalDateTime utc(Instant at) {
        return LocalDateTime.ofInstant(at, ZoneOffset.UTC);
    }

    private static Instant instant(java.sql.ResultSet rs, String column) throws java.sql.SQLException {
        LocalDateTime at = rs.getObject(column, LocalDateTime.class);
        return at == null ? null : at.toInstant(ZoneOffset.UTC);
    }
}
