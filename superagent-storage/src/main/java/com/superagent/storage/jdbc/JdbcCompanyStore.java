package com.superagent.storage.jdbc;

import com.superagent.core.tenant.Company;
import com.superagent.core.tenant.CompanyStore;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * Companies, one row each: a platform table (in the shared database only, see {@link PgSchema}), the one store not
 * scoped by the current company. A save replaces the whole row.
 */
public class JdbcCompanyStore implements CompanyStore {

    private static final RowMapper<Company> MAPPER = (rs, n) -> new Company(rs.getString("id"), rs.getString("name"),
            rs.getBoolean("enabled"), emptyToNull(rs.getString("data_key_cipher")),
            rs.getObject("max_users", Integer.class), rs.getObject("max_running_tasks", Integer.class),
            rs.getObject("monthly_budget_usd", Double.class),
            rs.getTimestamp("created_at").toInstant(), rs.getTimestamp("updated_at").toInstant());

    private final JdbcTemplate jdbc;

    public JdbcCompanyStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public List<Company> list() {
        return jdbc.query("SELECT * FROM company ORDER BY created_at", MAPPER);
    }

    @Override
    public Optional<Company> find(String id) {
        return jdbc.query("SELECT * FROM company WHERE id = ?", MAPPER, id).stream().findFirst();
    }

    @Override
    public Company save(Company c) {
        Instant now = Instant.now();
        Company row = new Company(c.id(), c.name(), c.enabled(), c.dataKeyCipher(), c.maxUsers(), c.maxRunningTasks(),
                c.monthlyBudgetUsd(), c.createdAt() == null ? now : c.createdAt(), now);
        jdbc.update("""
                INSERT INTO company (id, name, enabled, data_key_cipher, max_users, max_running_tasks,
                  monthly_budget_usd, created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (id) DO UPDATE SET name = EXCLUDED.name, enabled = EXCLUDED.enabled,
                  data_key_cipher = EXCLUDED.data_key_cipher, max_users = EXCLUDED.max_users,
                  max_running_tasks = EXCLUDED.max_running_tasks, monthly_budget_usd = EXCLUDED.monthly_budget_usd,
                  created_at = EXCLUDED.created_at, updated_at = EXCLUDED.updated_at
                """, row.id(), row.name(),
                row.enabled(), row.dataKeyCipher(), row.maxUsers(), row.maxRunningTasks(),
                row.monthlyBudgetUsd(), Timestamp.from(row.createdAt()), Timestamp.from(row.updatedAt()));
        return row;
    }

    private static String emptyToNull(String v) {
        return v == null || v.isEmpty() ? null : v;
    }
}
