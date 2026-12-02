package com.superagent.storage.jdbc;

import com.superagent.core.quota.UserQuotaStore;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.LinkedHashMap;
import java.util.Map;

/** MySQL per-person limits and the reminders sent, both per company. */
public class MysqlUserQuotaStore implements UserQuotaStore {

    private final JdbcTemplate jdbc;

    public MysqlUserQuotaStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
        TenantSchema.create(jdbc, """
                CREATE TABLE IF NOT EXISTS user_quota (
                  company_id  VARCHAR(64)  NOT NULL,
                  user_id     VARCHAR(128) NOT NULL,
                  monthly_usd DOUBLE       NOT NULL,
                  PRIMARY KEY (company_id, user_id)
                ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
                """);
        TenantSchema.create(jdbc, """
                CREATE TABLE IF NOT EXISTS user_quota_reminder (
                  company_id VARCHAR(64)  NOT NULL,
                  user_id    VARCHAR(128) NOT NULL,
                  month      VARCHAR(7)   NOT NULL,
                  percent    INT          NOT NULL,
                  PRIMARY KEY (company_id, user_id, month, percent)
                ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
                """);
    }

    @Override
    public Map<String, Double> limits() {
        Map<String, Double> out = new LinkedHashMap<>();
        jdbc.query("SELECT user_id, monthly_usd FROM user_quota WHERE company_id = ?",
                rs -> { out.put(rs.getString("user_id"), rs.getDouble("monthly_usd")); }, TenantSchema.company());
        return out;
    }

    @Override
    public void setLimit(String userId, Double usd) {
        String company = TenantSchema.company();
        if (usd == null) {
            jdbc.update("DELETE FROM user_quota WHERE company_id = ? AND user_id = ?", company, userId);
        } else {
            jdbc.update("REPLACE INTO user_quota (company_id, user_id, monthly_usd) VALUES (?, ?, ?)", company, userId, usd);
        }
    }

    @Override
    public boolean markReminded(String userId, String month, int percent) {
        try {
            jdbc.update("INSERT INTO user_quota_reminder (company_id, user_id, month, percent) VALUES (?, ?, ?, ?)",
                    TenantSchema.company(), userId, month, percent);
            return true;
        } catch (DuplicateKeyException already) {
            return false;
        }
    }
}
