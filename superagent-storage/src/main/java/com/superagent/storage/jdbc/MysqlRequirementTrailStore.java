package com.superagent.storage.jdbc;

import com.superagent.core.requirement.RequirementTrailStore;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** MySQL: which tasks were done for a requirement, its tags and its progress record, for any source. */
public class MysqlRequirementTrailStore implements RequirementTrailStore {

    private final JdbcTemplate jdbc;

    public MysqlRequirementTrailStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
        TenantSchema.create(jdbc, """
                CREATE TABLE IF NOT EXISTS requirement_task (
                  company_id VARCHAR(64)  NOT NULL,
                  task_id    VARCHAR(64)  NOT NULL,
                  scope_id VARCHAR(64)  NOT NULL,
                  req_ref    VARCHAR(255) NOT NULL,
                  created_at DATETIME(3)  NOT NULL,
                  PRIMARY KEY (company_id, task_id),
                  KEY idx_reqtask_req (company_id, scope_id, req_ref)
                ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
                """);
        TenantSchema.create(jdbc, """
                CREATE TABLE IF NOT EXISTS requirement_tag (
                  company_id VARCHAR(64)  NOT NULL,
                  scope_id VARCHAR(64)  NOT NULL,
                  req_ref    VARCHAR(255) NOT NULL,
                  tag        VARCHAR(32)  NOT NULL,
                  by_person  BOOLEAN      NOT NULL,
                  position   INT          NOT NULL,
                  created_at DATETIME(3)  NOT NULL,
                  PRIMARY KEY (company_id, scope_id, req_ref, tag)
                ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
                """);
        TenantSchema.create(jdbc, """
                CREATE TABLE IF NOT EXISTS requirement_event (
                  company_id VARCHAR(64)  NOT NULL,
                  id         VARCHAR(64)  NOT NULL,
                  scope_id VARCHAR(64)  NOT NULL,
                  req_ref    VARCHAR(255) NOT NULL,
                  action     VARCHAR(32)  NOT NULL,
                  detail     TEXT,
                  reason     TEXT,
                  task_id    VARCHAR(64),
                  actor      VARCHAR(255),
                  at         DATETIME(3)  NOT NULL,
                  PRIMARY KEY (company_id, id),
                  KEY idx_reqevent_req (company_id, scope_id, req_ref, at)
                ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
                """);
        for (String table : List.of("requirement_task", "requirement_tag", "requirement_event")) {
            if (!TenantSchema.hasColumn(jdbc, table, "scope_id")) {
                jdbc.execute("ALTER TABLE " + table + " RENAME COLUMN project_id TO scope_id");
            }
        }
    }

    @Override
    public void linkTask(String taskId, String scopeId, String ref) {
        String company = TenantSchema.company();
        jdbc.update("INSERT INTO requirement_task (company_id, task_id, scope_id, req_ref, created_at) VALUES (?, ?, ?, ?, ?)"
                        + " ON DUPLICATE KEY UPDATE scope_id = VALUES(scope_id), req_ref = VALUES(req_ref), created_at = VALUES(created_at)",
                company, taskId, scopeId, ref, Timestamp.from(Instant.now()));
    }

    @Override
    public Optional<TaskLink> requirementOf(String taskId) {
        return jdbc.query("SELECT task_id, scope_id, req_ref FROM requirement_task WHERE company_id = ? AND task_id = ?",
                (rs, i) -> new TaskLink(rs.getString(1), rs.getString(2), rs.getString(3)), TenantSchema.company(), taskId)
                .stream().findFirst();
    }

    @Override
    public List<String> tasks(String scopeId, String ref) {
        return jdbc.queryForList("SELECT task_id FROM requirement_task WHERE company_id = ? AND scope_id = ? AND req_ref = ?"
                + " ORDER BY created_at", String.class, TenantSchema.company(), scopeId, ref);
    }

    @Override
    public Map<String, List<String>> tasksByRequirement(String scopeId) {
        Map<String, List<String>> out = new LinkedHashMap<>();
        jdbc.query("SELECT req_ref, task_id FROM requirement_task WHERE company_id = ? AND scope_id = ? ORDER BY created_at",
                rs -> {
                    out.computeIfAbsent(rs.getString(1), k -> new ArrayList<>()).add(rs.getString(2));
                }, TenantSchema.company(), scopeId);
        return out;
    }

    @Override
    public List<Tag> tags(String scopeId, String ref) {
        return jdbc.query("SELECT tag, by_person FROM requirement_tag WHERE company_id = ? AND scope_id = ? AND req_ref = ?"
                + " ORDER BY position", (rs, i) -> new Tag(rs.getString(1), rs.getBoolean(2)),
                TenantSchema.company(), scopeId, ref);
    }

    @Override
    public Map<String, List<Tag>> tagsByRequirement(String scopeId) {
        Map<String, List<Tag>> out = new LinkedHashMap<>();
        jdbc.query("SELECT req_ref, tag, by_person FROM requirement_tag WHERE company_id = ? AND scope_id = ?"
                + " ORDER BY position", rs -> {
                    out.computeIfAbsent(rs.getString(1), k -> new ArrayList<>()).add(new Tag(rs.getString(2), rs.getBoolean(3)));
                }, TenantSchema.company(), scopeId);
        return out;
    }

    @Override
    public void setTags(String scopeId, String ref, List<Tag> tags) {
        String company = TenantSchema.company();
        jdbc.update("DELETE FROM requirement_tag WHERE company_id = ? AND scope_id = ? AND req_ref = ?", company, scopeId, ref);
        Timestamp now = Timestamp.from(Instant.now());
        for (int i = 0; i < tags.size(); i++) {
            jdbc.update("INSERT INTO requirement_tag (company_id, scope_id, req_ref, tag, by_person, position, created_at)"
                    + " VALUES (?, ?, ?, ?, ?, ?, ?)", company, scopeId, ref, tags.get(i).tag(), tags.get(i).byPerson(), i, now);
        }
    }

    @Override
    public void append(Event e) {
        jdbc.update("INSERT INTO requirement_event (company_id, id, scope_id, req_ref, action, detail, reason, task_id, actor, at)"
                + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)", TenantSchema.company(), e.id(), e.scopeId(), e.ref(), e.action(),
                e.detail(), e.reason(), e.taskId(), e.actor(), Timestamp.from(e.at()));
    }

    @Override
    public List<Event> events(String scopeId, String ref) {
        return jdbc.query("SELECT id, scope_id, req_ref, action, detail, reason, task_id, actor, at FROM requirement_event"
                        + " WHERE company_id = ? AND scope_id = ? AND req_ref = ? ORDER BY at, id",
                (rs, i) -> new Event(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5),
                        rs.getString(6), rs.getString(7), rs.getString(8), rs.getTimestamp(9).toInstant()),
                TenantSchema.company(), scopeId, ref);
    }
}
