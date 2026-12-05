package com.superagent.storage.jdbc;

import com.superagent.core.user.User;
import com.superagent.core.user.PhoneNumbers;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.ResultSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** MySQL user store: update-or-insert, hard delete. */
public class MysqlUserStore extends AbstractJdbcUserStore {

    private static final Logger log = LoggerFactory.getLogger(MysqlUserStore.class);

    private static final List<String> SCHEMA = List.of(
            """
            CREATE TABLE IF NOT EXISTS app_user (
              company_id    VARCHAR(64)  NOT NULL,
              id            VARCHAR(64)  NOT NULL,
              username      VARCHAR(190) NOT NULL,
              display_name  VARCHAR(255),
              roles         VARCHAR(512),
              enabled       TINYINT(1)   NOT NULL DEFAULT 1,
              password_hash VARCHAR(255),
              phone         VARCHAR(32),
              external_id   VARCHAR(255),
              source        VARCHAR(16)  NOT NULL,
              created_at    DATETIME(3)  NOT NULL,
              updated_at    DATETIME(3)  NOT NULL,
              must_change_password TINYINT(1) NOT NULL DEFAULT 0,
              last_login_method VARCHAR(32),
              PRIMARY KEY (company_id, id),
              UNIQUE KEY uq_user_username (company_id, username),
              UNIQUE KEY uq_user_phone (phone), -- global on purpose: one number is one person across all companies, so sign-in by phone is unambiguous
              KEY idx_user_external (company_id, external_id)
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
            """);

    public MysqlUserStore(JdbcTemplate jdbc) {
        super(jdbc, SCHEMA);
        addUniquePhone();
        if (!TenantSchema.hasColumn(jdbc, "app_user", "last_login_method")) {
            jdbc.execute("ALTER TABLE app_user ADD COLUMN last_login_method VARCHAR(32)");
        }
    }

    /**
     * Tables from before phone numbers were unique: count the gaps and duplicates, and refuse to go on while two
     * users share a number (the admin must settle who owns it; nothing is changed for them). Otherwise store the
     * numbers in their one form and add the key.
     */
    private void addUniquePhone() {
        if (hasUniquePhone()) {
            return;
        }
        Map<String, Integer> seen = new HashMap<>();
        Map<String, String> normalized = new HashMap<>();
        int blank = 0;
        for (Map<String, Object> row : jdbc.queryForList("SELECT company_id, id, phone FROM app_user")) {
            String phone = row.get("phone") == null ? "" : row.get("phone").toString().trim();
            if (phone.isEmpty()) {
                blank++;
                continue;
            }
            String stored = tryNormalize(phone);
            seen.merge(stored, 1, Integer::sum);
            if (!stored.equals(row.get("phone"))) {
                normalized.put(row.get("company_id") + "\u0000" + row.get("id"), stored);
            }
        }
        long duplicates = seen.values().stream().filter(n -> n > 1).count();
        log.info("app_user phone migration: {} users without a phone number, {} phone numbers used by more than one user", blank, duplicates);
        if (duplicates > 0) {
            throw new IllegalStateException("Cannot make app_user.phone unique: " + duplicates
                    + " phone number(s) belong to more than one user. Fix them by hand (see the duplicates in app_user.phone), then restart.");
        }
        jdbc.update("UPDATE app_user SET phone = NULL WHERE phone = ''");
        normalized.forEach((key, stored) -> {
            String[] k = key.split("\u0000", 2);
            jdbc.update("UPDATE app_user SET phone = ? WHERE company_id = ? AND id = ?", stored, k[0], k[1]);
        });
        jdbc.execute("CREATE UNIQUE INDEX uq_user_phone ON app_user (phone)"); // works on MySQL and H2 alike
    }

    private static String tryNormalize(String phone) {
        try {
            return PhoneNumbers.normalize(phone);
        } catch (IllegalArgumentException notMainland) {
            return phone;
        }
    }

    private boolean hasUniquePhone() {
        return Boolean.TRUE.equals(jdbc.execute((java.sql.Connection c) -> {
            for (String table : new String[]{"app_user", "APP_USER"}) {
                try (ResultSet rs = c.getMetaData().getIndexInfo(c.getCatalog(), null, table, true, false)) {
                    while (rs.next()) {
                        if ("uq_user_phone".equalsIgnoreCase(rs.getString("INDEX_NAME"))) {
                            return true;
                        }
                    }
                }
            }
            return false;
        }));
    }

    @Override
    protected String userFinal() {
        return "";
    }

    // Update by (company, id), else insert: a username taken in the company then fails on the unique key instead of
    // overwriting that other user.
    @Override
    public User save(User u) {
        int updated = jdbc.update("UPDATE app_user SET username = ?, display_name = ?, roles = ?, enabled = ?, "
                        + "password_hash = ?, phone = ?, external_id = ?, source = ?, updated_at = ?, must_change_password = ? "
                        + "WHERE company_id = ? AND id = ?",
                u.username(), nn(u.displayName()), String.join(",", u.roles()), u.enabled(), nn(u.passwordHash()),
                phoneOrNull(u.phone()), nn(u.externalId()), u.source().name(), utc(u.updatedAt()), u.mustChangePassword(), TenantSchema.company(), u.id());
        if (updated == 0) {
            insert(u);
        }
        return u;
    }

    @Override
    public void delete(String id) {
        jdbc.update("DELETE FROM app_user WHERE company_id = ? AND id = ?", TenantSchema.company(), id);
    }
}
