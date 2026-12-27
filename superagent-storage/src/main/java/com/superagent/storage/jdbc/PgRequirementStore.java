package com.superagent.storage.jdbc;

import com.superagent.core.requirement.NeedsYou;
import com.superagent.core.requirement.Requirement;
import com.superagent.core.requirement.RequirementOrigin;
import com.superagent.core.requirement.RequirementPriority;
import com.superagent.core.requirement.RequirementSource;
import com.superagent.core.requirement.RequirementStatus;
import com.superagent.core.requirement.RequirementStore;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.function.IntFunction;

/** Built-in requirements, and which source each project uses (with the built-in number counter). */
public class PgRequirementStore implements RequirementStore {

    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;

    public PgRequirementStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
        this.transactions = new TransactionTemplate(new DataSourceTransactionManager(jdbc.getDataSource()));
    }

    private static final String COLUMNS = "id, project_id, number, title, description, page_prd, priority, status, "
            + "needs_you, needs_note, approved, origin, owner, created_by, created_at, updated_at, sort_order, parent_ref";

    private static final RowMapper<Requirement> ROW = (rs, i) -> new Requirement(rs.getString("id"),
            rs.getString("project_id"), RequirementSource.BUILTIN, String.valueOf(rs.getInt("number")), rs.getString("title"),
            rs.getString("description"), rs.getString("page_prd"), RequirementStatus.valueOf(rs.getString("status")),
            rs.getString("needs_you") == null ? null : NeedsYou.valueOf(rs.getString("needs_you")), rs.getString("needs_note"),
            RequirementPriority.valueOf(rs.getString("priority")), rs.getBoolean("approved"),
            RequirementOrigin.valueOf(rs.getString("origin")), rs.getString("owner"), rs.getString("created_by"), null,
            List.of(), PgTime.instant(rs, "created_at"), PgTime.instant(rs, "updated_at"),
            rs.getInt("sort_order"), rs.getString("parent_ref"));

    @Override
    public List<Requirement> list(String scopeId) {
        return jdbc.query("SELECT " + COLUMNS + " FROM requirement WHERE company_id = ? AND scope_id = ? AND NOT deleted"
                + " ORDER BY CASE priority WHEN 'HIGH' THEN 0 WHEN 'NORMAL' THEN 1 ELSE 2 END, sort_order, number",
                ROW, TenantSchema.company(), scopeId);
    }

    @Override
    public List<Requirement> needingYou(int limit) {
        return jdbc.query("SELECT " + COLUMNS + " FROM requirement WHERE company_id = ? AND NOT deleted"
                + " AND needs_you IS NOT NULL ORDER BY updated_at LIMIT ?", ROW, TenantSchema.company(), limit);
    }

    @Override
    public Optional<Requirement> find(String scopeId, String key) {
        int number;
        try {
            number = Integer.parseInt(key.startsWith("#") ? key.substring(1) : key);
        } catch (NumberFormatException e) {
            return Optional.empty();
        }
        return jdbc.query("SELECT " + COLUMNS + " FROM requirement WHERE company_id = ? AND scope_id = ? AND number = ?"
                + " AND NOT deleted", ROW, TenantSchema.company(), scopeId, number).stream().findFirst();
    }

    @Override
    public void save(Requirement r) {
        String company = TenantSchema.company();
        int number = Integer.parseInt(r.key());
        Object[] values = {r.title(), r.description(), r.pagePrd(), r.priority().name(), r.status().name(),
                r.needsYou() == null ? null : r.needsYou().name(), r.needsNote(), r.approved(), r.origin().name(),
                r.owner(), r.createdBy(), r.sortOrder(), r.parentRef(), PgTime.ts(r.updatedAt())};
        int updated = jdbc.update("UPDATE requirement SET title = ?, description = ?, page_prd = ?, priority = ?, status = ?,"
                + " needs_you = ?, needs_note = ?, approved = ?, origin = ?, owner = ?, created_by = ?, sort_order = ?, parent_ref = ?, updated_at = ?"
                + " WHERE company_id = ? AND id = ?", concat(values, company, r.id()));
        if (updated == 0) {
            jdbc.update("INSERT INTO requirement (company_id, id, project_id, scope_id, number, title, description, page_prd, priority,"
                    + " status, needs_you, needs_note, approved, origin, owner, created_by, sort_order, parent_ref, deleted, created_at, updated_at)"
                    + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, FALSE, ?, ?)",
                    company, r.id(), r.projectId(), RequirementSource.scopeOf(r.projectId()), number, r.title(), r.description(),
                    r.pagePrd(), r.priority().name(), r.status().name(),
                    r.needsYou() == null ? null : r.needsYou().name(), r.needsNote(), r.approved(), r.origin().name(),
                    r.owner(), r.createdBy(), r.sortOrder(), r.parentRef(), PgTime.ts(r.createdAt()), PgTime.ts(r.updatedAt()));
        }
    }

    @Override
    public void delete(String scopeId, String key) {
        jdbc.update("UPDATE requirement SET deleted = TRUE, updated_at = ? WHERE company_id = ? AND scope_id = ? AND number = ?",
                PgTime.ts(Instant.now()), TenantSchema.company(), scopeId, Integer.parseInt(key));
    }

    @Override
    public Requirement create(String scopeId, IntFunction<Requirement> draft) {
        return transactions.execute(status -> {
            int number = RequirementSource.POOL_SCOPE.equals(scopeId) ? nextPoolNumber() : nextProjectNumber(scopeId);
            Requirement requirement = draft.apply(number);
            save(requirement);
            return requirement;
        });
    }

    private int nextProjectNumber(String projectId) {
        Integer number = jdbc.queryForObject("INSERT INTO requirement_binding (company_id, project_id, next_number, updated_at)"
                + " VALUES (?, ?, 2, ?) ON CONFLICT (company_id, project_id) DO UPDATE SET"
                + " next_number = requirement_binding.next_number + 1 RETURNING next_number - 1",
                Integer.class, TenantSchema.company(), projectId, PgTime.ts(Instant.now()));
        return number == null ? 1 : number;
    }

    private int nextPoolNumber() {
        Integer number = jdbc.queryForObject("INSERT INTO requirement_pool_sequence (company_id, next_number) VALUES (?, 2)"
                + " ON CONFLICT (company_id) DO UPDATE SET next_number = requirement_pool_sequence.next_number + 1"
                + " RETURNING next_number - 1", Integer.class, TenantSchema.company());
        return number == null ? 1 : number;
    }

    private static Object[] concat(Object[] a, Object... b) {
        Object[] out = java.util.Arrays.copyOf(a, a.length + b.length);
        System.arraycopy(b, 0, out, a.length, b.length);
        return out;
    }
}
