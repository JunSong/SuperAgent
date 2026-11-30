package com.superagent.storage.jdbc;

import com.superagent.core.agent.Agent;
import com.superagent.core.agent.AgentKind;
import com.superagent.core.agent.AgentStatus;
import com.superagent.core.agent.AgentStore;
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
 * JDBC {@link AgentStore} shared by MySQL and ClickHouse, mirroring
 * {@link AbstractJdbcTaskStore}. Timestamps are stored as UTC {@link LocalDateTime}.
 * Backends differ only in {@link #update} and whether reads need {@code FINAL}.
 */
abstract class AbstractJdbcAgentStore implements AgentStore {

    protected final JdbcTemplate jdbc;

    protected AbstractJdbcAgentStore(JdbcTemplate jdbc, List<String> schemaDdl) {
        this.jdbc = jdbc;
        for (String ddl : schemaDdl) {
            TenantSchema.create(jdbc, ddl);
        }
    }

    /** "" for MySQL, " FINAL" for ClickHouse. */
    protected abstract String agentFinal();

    private final RowMapper<Agent> mapper = (rs, n) -> new Agent(
            rs.getString("id"),
            rs.getString("name"),
            emptyToNull(rs.getString("avatar")),
            emptyToNull(rs.getString("character_key")),
            emptyToNull(rs.getString("persona")),
            emptyToNull(rs.getString("model")),
            AgentStatus.valueOf(rs.getString("status")),
            emptyToNull(rs.getString("owner")),
            kind(rs.getString("kind")),
            instant(rs, "created_at"),
            instant(rs, "updated_at"),
            emptyToNull(rs.getString("tier")));

    protected static final String COLUMNS = "(company_id, id, name, avatar, character_key, persona, model, status, owner, kind, "
            + "created_at, updated_at, tier)";
    protected static final String VALUES = " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";

    protected Object[] params(Agent a) {
        return new Object[]{
                TenantSchema.company(), a.id(), nn(a.name()), nn(a.avatar()), nn(a.character()), nn(a.persona()), nn(a.model()), a.status().name(),
                nn(a.owner()), a.kind().name(), utc(a.createdAt()), utc(a.updatedAt()), nn(a.tier())};
    }

    protected void insert(Agent a) {
        jdbc.update("INSERT INTO agent " + COLUMNS + VALUES, params(a));
    }

    /** Rows written before agents had a kind read back as standard agents. */
    private static AgentKind kind(String value) {
        return value == null || value.isEmpty() ? AgentKind.STANDARD : AgentKind.valueOf(value);
    }

    @Override
    public Agent create(Agent a) {
        insert(a);
        return a;
    }

    @Override
    public Optional<Agent> find(String id) {
        return jdbc.query("SELECT * FROM agent" + agentFinal() + " WHERE company_id = ? AND id = ?", mapper, TenantSchema.company(), id)
                .stream().findFirst();
    }

    @Override
    public List<Agent> list() {
        return jdbc.query("SELECT * FROM agent" + agentFinal() + " WHERE company_id = ? ORDER BY updated_at DESC", mapper,
                TenantSchema.company());
    }

    // update is backend-specific (MySQL UPDATE vs ClickHouse re-insert).

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        LocalDateTime ldt = rs.getObject(column, LocalDateTime.class);
        return ldt == null ? null : ldt.toInstant(ZoneOffset.UTC);
    }

    protected static LocalDateTime utc(Instant instant) {
        return instant == null ? null : LocalDateTime.ofInstant(instant, ZoneOffset.UTC);
    }

    protected static String nn(String value) {
        return value == null ? "" : value;
    }

    private static String emptyToNull(String value) {
        return value == null || value.isEmpty() ? null : value;
    }
}
