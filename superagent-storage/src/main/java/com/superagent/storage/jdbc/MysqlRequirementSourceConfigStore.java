package com.superagent.storage.jdbc;

import com.superagent.core.requirement.RequirementSourceConfig;
import com.superagent.core.requirement.RequirementSourceConfigStore;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.Optional;

/** One company's requirement source configuration: a single row per company. */
public class MysqlRequirementSourceConfigStore implements RequirementSourceConfigStore {

    private final JdbcTemplate jdbc;

    public MysqlRequirementSourceConfigStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
        TenantSchema.create(jdbc, """
                CREATE TABLE IF NOT EXISTS requirement_source_config (
                  company_id   VARCHAR(64) NOT NULL PRIMARY KEY,
                  source_key   VARCHAR(32) NOT NULL,
                  connector_id VARCHAR(64),
                  mapping_json MEDIUMTEXT,
                  state        VARCHAR(16) NOT NULL,
                  confirmed_by VARCHAR(64),
                  confirmed_at DATETIME(3),
                  updated_at   DATETIME(3) NOT NULL
                ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
                """);
    }

    @Override
    public Optional<RequirementSourceConfig> find() {
        return jdbc.query("SELECT source_key, connector_id, mapping_json, state, confirmed_by, confirmed_at, updated_at"
                        + " FROM requirement_source_config WHERE company_id = ?",
                (rs, i) -> new RequirementSourceConfig(rs.getString(1), rs.getString(2), rs.getString(3),
                        RequirementSourceConfig.State.valueOf(rs.getString(4)), rs.getString(5),
                        rs.getTimestamp(6) == null ? null : rs.getTimestamp(6).toInstant(),
                        rs.getTimestamp(7).toInstant()),
                TenantSchema.company()).stream().findFirst();
    }

    @Override
    public void save(RequirementSourceConfig c) {
        jdbc.update("INSERT INTO requirement_source_config (company_id, source_key, connector_id, mapping_json, state,"
                        + " confirmed_by, confirmed_at, updated_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?)"
                        + " ON DUPLICATE KEY UPDATE source_key = VALUES(source_key), connector_id = VALUES(connector_id),"
                        + " mapping_json = VALUES(mapping_json), state = VALUES(state), confirmed_by = VALUES(confirmed_by),"
                        + " confirmed_at = VALUES(confirmed_at), updated_at = VALUES(updated_at)",
                TenantSchema.company(), c.sourceKey(), c.connectorId(), c.mappingJson(), c.state().name(),
                c.confirmedBy(), c.confirmedAt() == null ? null : Timestamp.from(c.confirmedAt()),
                Timestamp.from(c.updatedAt() == null ? Instant.now() : c.updatedAt()));
    }
}
