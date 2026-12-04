package com.superagent.storage.jdbc;

import com.superagent.core.connector.Connector;
import com.superagent.core.connector.ConnectorAuthMethod;
import com.superagent.core.connector.ConnectorCategory;
import com.superagent.core.connector.ConnectorKind;
import com.superagent.core.connector.ConnectorStore;
import com.superagent.core.connector.ConnectorTransport;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;

/**
 * JDBC {@link ConnectorStore} shared by MySQL and ClickHouse. Timestamps are
 * stored as UTC {@link LocalDateTime} so they round-trip across drivers. Backends
 * differ only in {@link #save} and whether reads need {@code FINAL}.
 */
abstract class AbstractJdbcConnectorStore implements ConnectorStore {

    protected static final String COLUMNS = "(company_id, id, name, description, kind, auth_method, enabled, transport, endpoint, "
            + "token_env, created_at, updated_at, category, is_required)";
    protected static final String VALUES = "(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";

    protected final JdbcTemplate jdbc;

    protected AbstractJdbcConnectorStore(JdbcTemplate jdbc, List<String> schemaDdl) {
        this.jdbc = jdbc;
        for (String ddl : schemaDdl) {
            TenantSchema.create(jdbc, ddl);
        }
    }

    /** "" for MySQL, " FINAL" for ClickHouse. */
    protected abstract String connectorFinal();

    private final RowMapper<Connector> mapper = (rs, n) -> new Connector(
            rs.getString("id"),
            rs.getString("name"),
            emptyToNull(rs.getString("description")),
            ConnectorKind.valueOf(rs.getString("kind")),
            ConnectorAuthMethod.valueOf(rs.getString("auth_method")),
            rs.getInt("enabled") != 0,
            ConnectorTransport.valueOf(rs.getString("transport")),
            emptyToNull(rs.getString("endpoint")),
            emptyToNull(rs.getString("token_env")),
            instant(rs, "created_at"),
            instant(rs, "updated_at"),
            // Rows written before categories existed read as OTHER.
            categoryOf(rs.getString("category")),
            rs.getInt("is_required") != 0);

    @Override
    public List<Connector> listConnectors() {
        return jdbc.query("SELECT * FROM connector" + connectorFinal() + " WHERE company_id = ? ORDER BY created_at", mapper,
                TenantSchema.company());
    }

    @Override
    public Optional<Connector> findConnector(String id) {
        return jdbc.query("SELECT * FROM connector" + connectorFinal() + " WHERE company_id = ? AND id = ?", mapper,
                        TenantSchema.company(), id)
                .stream().findFirst();
    }

    protected Object[] params(Connector c) {
        return new Object[]{TenantSchema.company(), c.id(), c.name(), nn(c.description()), c.kind().name(), c.authMethod().name(),
                c.enabled() ? 1 : 0, c.transport().name(), nn(c.endpoint()), nn(c.tokenEnv()),
                utc(c.createdAt()), utc(c.updatedAt()), c.category().name(), c.required() ? 1 : 0};
    }

    private static ConnectorCategory categoryOf(String name) {
        if (name == null || name.isBlank()) {
            return ConnectorCategory.OTHER;
        }
        try {
            return ConnectorCategory.valueOf(name);
        } catch (IllegalArgumentException e) {
            return ConnectorCategory.OTHER;
        }
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        LocalDateTime ldt = rs.getObject(column, LocalDateTime.class);
        return ldt == null ? null : ldt.toInstant(ZoneOffset.UTC);
    }

    protected static LocalDateTime utc(Instant instant) {
        return LocalDateTime.ofInstant(instant, ZoneOffset.UTC);
    }

    protected static String nn(String value) {
        return value == null ? "" : value;
    }

    private static String emptyToNull(String value) {
        return value == null || value.isEmpty() ? null : value;
    }
}
