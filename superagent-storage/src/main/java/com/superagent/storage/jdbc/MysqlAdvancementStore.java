package com.superagent.storage.jdbc;

import com.superagent.core.advancement.AdvanceAction;
import com.superagent.core.advancement.AdvancementRun;
import com.superagent.core.advancement.AdvancementStore;
import com.superagent.core.advancement.WaitKind;
import com.superagent.core.advancement.WorkItem;
import com.superagent.core.advancement.WorkItemType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;

/** MySQL advancement store: one row per work item (where it stands, who holds it) and an append-only log. */
public class MysqlAdvancementStore implements AdvancementStore {

    private static final String ACTED = "'" + AdvanceAction.ANSWER.name() + "','" + AdvanceAction.APPROVE.name() + "','"
            + AdvanceAction.RETRY_STRONGER.name() + "'";

    private final JdbcTemplate jdbc;

    public MysqlAdvancementStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
        TenantSchema.create(jdbc, """
                CREATE TABLE IF NOT EXISTS advancement_item (
                  company_id  VARCHAR(64)  NOT NULL,
                  item_type   VARCHAR(32)  NOT NULL,
                  ref_id      VARCHAR(64)  NOT NULL,
                  owner       VARCHAR(255) NOT NULL,
                  project_id  VARCHAR(64),
                  wait_kind   VARCHAR(32),
                  question_id VARCHAR(128),
                  state       VARCHAR(16)  NOT NULL,
                  auto_steps  INT          NOT NULL,
                  retried     TINYINT(1)   NOT NULL,
                  last_action VARCHAR(32),
                  last_reason TEXT,
                  remind_at   DATETIME(3),
                  reminded    TINYINT(1)   NOT NULL,
                  lease_until DATETIME(3),
                  created_at  DATETIME(3)  NOT NULL,
                  updated_at  DATETIME(3)  NOT NULL,
                  PRIMARY KEY (company_id, item_type, ref_id)
                ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
                """);
        TenantSchema.create(jdbc, """
                CREATE TABLE IF NOT EXISTS advancement_run (
                  company_id VARCHAR(64)  NOT NULL,
                  id         VARCHAR(64)  NOT NULL,
                  item_type  VARCHAR(32)  NOT NULL,
                  ref_id     VARCHAR(64)  NOT NULL,
                  owner      VARCHAR(255) NOT NULL,
                  wait_kind  VARCHAR(32),
                  action     VARCHAR(32)  NOT NULL,
                  reason     TEXT,
                  detail     TEXT,
                  at_time    DATETIME(3)  NOT NULL,
                  PRIMARY KEY (company_id, id),
                  KEY idx_advancement_run_owner (company_id, owner, at_time),
                  KEY idx_advancement_run_ref (company_id, item_type, ref_id, at_time)
                ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
                """);
    }

    private final RowMapper<WorkItem> itemMapper = (rs, n) -> new WorkItem(WorkItemType.valueOf(rs.getString("item_type")),
            rs.getString("ref_id"), rs.getString("owner"), rs.getString("project_id"), WaitKind.parse(rs.getString("wait_kind")),
            rs.getString("question_id"), rs.getString("state"), rs.getInt("auto_steps"), rs.getBoolean("retried"),
            rs.getString("last_action"), rs.getString("last_reason"), instant(rs.getObject("remind_at", LocalDateTime.class)),
            rs.getBoolean("reminded"), instant(rs.getObject("lease_until", LocalDateTime.class)),
            instant(rs.getObject("created_at", LocalDateTime.class)), instant(rs.getObject("updated_at", LocalDateTime.class)));

    private final RowMapper<AdvancementRun> runMapper = (rs, n) -> new AdvancementRun(rs.getString("id"),
            WorkItemType.valueOf(rs.getString("item_type")), rs.getString("ref_id"), rs.getString("owner"),
            WaitKind.parse(rs.getString("wait_kind")), AdvanceAction.valueOf(rs.getString("action")), rs.getString("reason"),
            rs.getString("detail"), instant(rs.getObject("at_time", LocalDateTime.class)));

    @Override
    public Optional<WorkItem> find(WorkItemType type, String refId) {
        return jdbc.query("SELECT * FROM advancement_item WHERE company_id = ? AND item_type = ? AND ref_id = ?", itemMapper,
                TenantSchema.company(), type.name(), refId).stream().findFirst();
    }

    /** Everything but the lease, which only {@link #claim} and {@link #release} move. */
    @Override
    public void save(WorkItem i) {
        jdbc.update("INSERT INTO advancement_item (company_id, item_type, ref_id, owner, project_id, wait_kind, question_id, "
                        + "state, auto_steps, retried, last_action, last_reason, remind_at, reminded, lease_until, created_at, "
                        + "updated_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, NULL, ?, ?) "
                        + "ON DUPLICATE KEY UPDATE owner=VALUES(owner), project_id=VALUES(project_id), wait_kind=VALUES(wait_kind), "
                        + "question_id=VALUES(question_id), state=VALUES(state), auto_steps=VALUES(auto_steps), "
                        + "retried=VALUES(retried), last_action=VALUES(last_action), last_reason=VALUES(last_reason), "
                        + "remind_at=VALUES(remind_at), reminded=VALUES(reminded), updated_at=VALUES(updated_at)",
                TenantSchema.company(), i.type().name(), i.refId(), i.owner(), i.projectId(),
                i.waitKind() == null ? null : i.waitKind().name(), i.questionId(), i.state(), i.autoSteps(), i.retried(),
                i.lastAction(), i.lastReason(), utc(i.remindAt()), i.reminded(), utc(i.createdAt()), utc(i.updatedAt()));
    }

    @Override
    public boolean claim(WorkItemType type, String refId, Instant now, Instant until) {
        return jdbc.update("UPDATE advancement_item SET lease_until = ? WHERE company_id = ? AND item_type = ? AND ref_id = ? "
                        + "AND (lease_until IS NULL OR lease_until < ?)",
                utc(until), TenantSchema.company(), type.name(), refId, utc(now)) == 1;
    }

    @Override
    public void release(WorkItemType type, String refId) {
        jdbc.update("UPDATE advancement_item SET lease_until = NULL WHERE company_id = ? AND item_type = ? AND ref_id = ?",
                TenantSchema.company(), type.name(), refId);
    }

    @Override
    public void log(AdvancementRun r) {
        jdbc.update("INSERT INTO advancement_run (company_id, id, item_type, ref_id, owner, wait_kind, action, reason, detail, "
                        + "at_time) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                TenantSchema.company(), r.id(), r.type().name(), r.refId(), r.owner(),
                r.waitKind() == null ? null : r.waitKind().name(), r.action().name(), r.reason(), r.detail(), utc(r.at()));
    }

    @Override
    public List<AdvancementRun> runs(String owner, int limit) {
        return owner == null
                ? jdbc.query("SELECT * FROM advancement_run WHERE company_id = ? ORDER BY at_time DESC LIMIT ?", runMapper,
                TenantSchema.company(), limit)
                : jdbc.query("SELECT * FROM advancement_run WHERE company_id = ? AND owner = ? ORDER BY at_time DESC LIMIT ?",
                runMapper, TenantSchema.company(), owner, limit);
    }

    @Override
    public int actedSince(String owner, Instant since) {
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM advancement_run WHERE company_id = ? AND owner = ? "
                + "AND at_time >= ? AND action IN (" + ACTED + ")", Integer.class, TenantSchema.company(), owner, utc(since));
        return n == null ? 0 : n;
    }

    private static LocalDateTime utc(Instant i) {
        return i == null ? null : LocalDateTime.ofInstant(i, ZoneOffset.UTC);
    }

    private static Instant instant(LocalDateTime t) {
        return t == null ? null : t.toInstant(ZoneOffset.UTC);
    }
}
