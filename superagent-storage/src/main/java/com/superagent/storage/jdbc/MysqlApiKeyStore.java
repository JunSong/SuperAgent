package com.superagent.storage.jdbc;

import com.superagent.core.apikey.ApiKey;
import com.superagent.core.apikey.ApiKeyStore;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;

/** MySQL: the company's shared API key pool, one row per key. */
public class MysqlApiKeyStore implements ApiKeyStore {

    private final JdbcTemplate jdbc;

    public MysqlApiKeyStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
        TenantSchema.create(jdbc, """
                CREATE TABLE IF NOT EXISTS api_key (
                  company_id       VARCHAR(64)   NOT NULL,
                  id               VARCHAR(64)   NOT NULL,
                  name             VARCHAR(255)  NOT NULL,
                  openai_base      VARCHAR(1024),
                  anthropic_base   VARCHAR(1024),
                  key_cipher       VARCHAR(4096) NOT NULL,
                  anthropic_bearer BOOLEAN       NOT NULL DEFAULT FALSE,
                  enabled          BOOLEAN       NOT NULL DEFAULT TRUE,
                  priority         INT           NOT NULL DEFAULT 1,
                  status           VARCHAR(16)   NOT NULL DEFAULT 'unknown',
                  last_error       VARCHAR(1000),
                  checked_at       DATETIME(3),
                  created_at       DATETIME(3)   NOT NULL,
                  updated_at       DATETIME(3)   NOT NULL,
                  PRIMARY KEY (company_id, id),
                  KEY idx_api_key_priority (company_id, priority)
                ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
                """);
    }

    private final RowMapper<ApiKey> mapper = (rs, i) -> new ApiKey(rs.getString("id"), rs.getString("name"),
            rs.getString("openai_base"), rs.getString("anthropic_base"), rs.getString("key_cipher"),
            rs.getBoolean("anthropic_bearer"), rs.getBoolean("enabled"), rs.getInt("priority"),
            rs.getString("status"), rs.getString("last_error"), instant(rs, "checked_at"),
            instant(rs, "created_at"), instant(rs, "updated_at"));

    @Override
    public List<ApiKey> list() {
        return jdbc.query("SELECT * FROM api_key WHERE company_id = ? ORDER BY priority, created_at",
                mapper, TenantSchema.company());
    }

    @Override
    public Optional<ApiKey> find(String id) {
        List<ApiKey> rows = jdbc.query("SELECT * FROM api_key WHERE company_id = ? AND id = ?", mapper,
                TenantSchema.company(), id);
        return rows.stream().findFirst();
    }

    @Override
    public ApiKey save(ApiKey k) {
        jdbc.update("REPLACE INTO api_key (company_id, id, name, openai_base, anthropic_base, key_cipher, "
                        + "anthropic_bearer, enabled, priority, status, last_error, checked_at, created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                TenantSchema.company(), k.id(), k.name(), k.openaiBaseUrl(), k.anthropicBaseUrl(), k.keyCipher(),
                k.anthropicBearer(), k.enabled(), k.priority(), k.status(), k.lastError(),
                utc(k.checkedAt()), utc(k.createdAt()), utc(k.updatedAt()));
        return k;
    }

    @Override
    public void delete(String id) {
        jdbc.update("DELETE FROM api_key WHERE company_id = ? AND id = ?", TenantSchema.company(), id);
    }

    private static LocalDateTime utc(Instant at) {
        return at == null ? null : LocalDateTime.ofInstant(at, ZoneOffset.UTC);
    }

    private static Instant instant(java.sql.ResultSet rs, String column) throws java.sql.SQLException {
        LocalDateTime at = rs.getObject(column, LocalDateTime.class);
        return at == null ? null : at.toInstant(ZoneOffset.UTC);
    }
}
