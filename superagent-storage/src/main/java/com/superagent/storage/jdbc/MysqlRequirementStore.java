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

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.function.IntFunction;

/** MySQL built-in requirements, and which source each project uses (with the built-in number counter). */
public class MysqlRequirementStore implements RequirementStore {

    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;

    public MysqlRequirementStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
        this.transactions = new TransactionTemplate(new DataSourceTransactionManager(jdbc.getDataSource()));
        TenantSchema.create(jdbc, """
                CREATE TABLE IF NOT EXISTS requirement (
                  company_id  VARCHAR(64)  NOT NULL,
                  id          VARCHAR(64)  NOT NULL,
                  project_id  VARCHAR(64),
                  scope_id    VARCHAR(64)  NOT NULL,
                  number      INT          NOT NULL,
                  title       VARCHAR(500) NOT NULL,
                  description MEDIUMTEXT,
                  priority    VARCHAR(8)   NOT NULL,
                  status      VARCHAR(16)  NOT NULL,
                  needs_you   VARCHAR(16),
                  needs_note  TEXT,
                  approved    BOOLEAN      NOT NULL,
                  origin      VARCHAR(16)  NOT NULL,
                  owner       VARCHAR(255) NOT NULL,
                  created_by  VARCHAR(255),
                  deleted     BOOLEAN      NOT NULL DEFAULT FALSE,
                  created_at  DATETIME(3)  NOT NULL,
                  updated_at  DATETIME(3)  NOT NULL,
                  PRIMARY KEY (company_id, id),
                  UNIQUE KEY uk_req_number (company_id, scope_id, number),
                  KEY idx_req_project (company_id, scope_id, status)
                ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
                """);
        // Renaming carries the existing indexes and values across together.
        if (!TenantSchema.hasColumn(jdbc, "requirement", "scope_id")) {
            jdbc.execute("ALTER TABLE requirement RENAME COLUMN project_id TO scope_id");
        }
        if (!TenantSchema.hasColumn(jdbc, "requirement", "project_id")) {
            jdbc.execute("ALTER TABLE requirement ADD COLUMN project_id VARCHAR(64)");
        }
        jdbc.update("UPDATE requirement SET project_id = scope_id WHERE project_id IS NULL AND scope_id <> ''");
        TenantSchema.create(jdbc, """
                CREATE TABLE IF NOT EXISTS requirement_pool_sequence (
                  company_id  VARCHAR(64) NOT NULL PRIMARY KEY,
                  next_number INT NOT NULL
                ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
                """);
        TenantSchema.create(jdbc, """
                CREATE TABLE IF NOT EXISTS requirement_binding (
                  company_id    VARCHAR(64)  NOT NULL,
                  project_id    VARCHAR(64)  NOT NULL,
                  external_proj VARCHAR(255),
                  external_proj_label VARCHAR(200),
                  next_number   INT          NOT NULL,
                  updated_at    DATETIME(3)  NOT NULL,
                  PRIMARY KEY (company_id, project_id)
                ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
                """);
        // The source and its connector moved to the company's requirement_source_config; a binding keeps
        // only which of the other side's projects this project is (the per-project number counter stays).
        if (TenantSchema.hasColumn(jdbc, "requirement_binding", "source_key")) {
            jdbc.execute("ALTER TABLE requirement_binding DROP COLUMN source_key");
        }
        if (TenantSchema.hasColumn(jdbc, "requirement_binding", "connector_id")) {
            jdbc.execute("ALTER TABLE requirement_binding DROP COLUMN connector_id");
        }
        if (!TenantSchema.hasColumn(jdbc, "requirement_binding", "external_proj_label")) {
            jdbc.execute("ALTER TABLE requirement_binding ADD COLUMN external_proj_label VARCHAR(200)");
        }
    }

    private static final String COLUMNS = "id, project_id, number, title, description, priority, status, needs_you, "
            + "needs_note, approved, origin, owner, created_by, created_at, updated_at";

    private static final RowMapper<Requirement> ROW = (rs, i) -> new Requirement(rs.getString("id"),
            rs.getString("project_id"), RequirementSource.BUILTIN, String.valueOf(rs.getInt("number")), rs.getString("title"),
            rs.getString("description"), RequirementStatus.valueOf(rs.getString("status")),
            rs.getString("needs_you") == null ? null : NeedsYou.valueOf(rs.getString("needs_you")), rs.getString("needs_note"),
            RequirementPriority.valueOf(rs.getString("priority")), rs.getBoolean("approved"),
            RequirementOrigin.valueOf(rs.getString("origin")), rs.getString("owner"), rs.getString("created_by"), null,
            List.of(), rs.getTimestamp("created_at").toInstant(), rs.getTimestamp("updated_at").toInstant());

    @Override
    public List<Requirement> list(String scopeId) {
        return jdbc.query("SELECT " + COLUMNS + " FROM requirement WHERE company_id = ? AND scope_id = ? AND deleted = FALSE"
                + " ORDER BY number", ROW, TenantSchema.company(), scopeId);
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
                + " AND deleted = FALSE", ROW, TenantSchema.company(), scopeId, number).stream().findFirst();
    }

    @Override
    public void save(Requirement r) {
        String company = TenantSchema.company();
        int number = Integer.parseInt(r.key());
        Object[] values = {r.title(), r.description(), r.priority().name(), r.status().name(),
                r.needsYou() == null ? null : r.needsYou().name(), r.needsNote(), r.approved(), r.origin().name(),
                r.owner(), r.createdBy(), Timestamp.from(r.updatedAt())};
        int updated = jdbc.update("UPDATE requirement SET title = ?, description = ?, priority = ?, status = ?, needs_you = ?,"
                + " needs_note = ?, approved = ?, origin = ?, owner = ?, created_by = ?, updated_at = ?"
                + " WHERE company_id = ? AND id = ?", concat(values, company, r.id()));
        if (updated == 0) {
            jdbc.update("INSERT INTO requirement (company_id, id, project_id, scope_id, number, title, description, priority, status,"
                    + " needs_you, needs_note, approved, origin, owner, created_by, deleted, created_at, updated_at)"
                    + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, FALSE, ?, ?)",
                    company, r.id(), r.projectId(), RequirementSource.scopeOf(r.projectId()), number, r.title(), r.description(), r.priority().name(), r.status().name(),
                    r.needsYou() == null ? null : r.needsYou().name(), r.needsNote(), r.approved(), r.origin().name(),
                    r.owner(), r.createdBy(), Timestamp.from(r.createdAt()), Timestamp.from(r.updatedAt()));
        }
    }

    @Override
    public void delete(String scopeId, String key) {
        jdbc.update("UPDATE requirement SET deleted = TRUE, updated_at = ? WHERE company_id = ? AND scope_id = ? AND number = ?",
                Timestamp.from(Instant.now()), TenantSchema.company(), scopeId, Integer.parseInt(key));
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
        String company = TenantSchema.company();
        jdbc.update("INSERT INTO requirement_binding (company_id, project_id, next_number, updated_at)"
                        + " VALUES (?, ?, 2, ?) ON DUPLICATE KEY UPDATE next_number = next_number + 1",
                company, projectId, Timestamp.from(Instant.now()));
        return jdbc.queryForObject("SELECT next_number FROM requirement_binding WHERE company_id = ? AND project_id = ?",
                Integer.class, company, projectId) - 1;
    }

    private int nextPoolNumber() {
        String company = TenantSchema.company();
        jdbc.update("INSERT INTO requirement_pool_sequence (company_id, next_number) VALUES (?, 2)"
                + " ON DUPLICATE KEY UPDATE next_number = next_number + 1", company);
        return jdbc.queryForObject("SELECT next_number FROM requirement_pool_sequence WHERE company_id = ?",
                Integer.class, company) - 1;
    }

    @Override
    public Optional<RequirementSource.SourceBinding> binding(String projectId) {
        return jdbc.query("SELECT project_id, external_proj, external_proj_label FROM requirement_binding"
                        + " WHERE company_id = ? AND project_id = ?",
                (rs, i) -> new RequirementSource.SourceBinding(rs.getString(1), rs.getString(2), rs.getString(3)),
                TenantSchema.company(), projectId).stream().findFirst();
    }

    @Override
    public void saveBinding(RequirementSource.SourceBinding b) {
        jdbc.update("INSERT INTO requirement_binding (company_id, project_id, external_proj, external_proj_label,"
                        + " next_number, updated_at) VALUES (?, ?, ?, ?, 1, ?)"
                        + " ON DUPLICATE KEY UPDATE external_proj = VALUES(external_proj),"
                        + " external_proj_label = VALUES(external_proj_label), updated_at = VALUES(updated_at)",
                TenantSchema.company(), b.projectId(), b.externalProject(), b.externalProjectLabel(),
                Timestamp.from(Instant.now()));
    }

    private static Object[] concat(Object[] a, Object... b) {
        Object[] out = java.util.Arrays.copyOf(a, a.length + b.length);
        System.arraycopy(b, 0, out, a.length, b.length);
        return out;
    }
}
