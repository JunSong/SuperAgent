package com.superagent.storage.jdbc;

import com.superagent.core.inbox.EventPriority;
import com.superagent.core.inbox.EventSource;
import com.superagent.core.inbox.EventSourceStore;
import com.superagent.core.inbox.InboxEvent;
import com.superagent.core.inbox.InboxEventStore;
import com.superagent.core.inbox.InboxMessagePage;
import com.superagent.core.inbox.InboxMessageQuery;
import com.superagent.core.inbox.InboxTodo;
import com.superagent.core.inbox.InboxTodoStore;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

/**
 * Received events, extracted to-dos and per-user source settings. Event ids are derived from source + external id
 * by the caller, so the primary key itself deduplicates redelivered messages.
 */
public class PgInboxStore implements InboxEventStore, InboxTodoStore, EventSourceStore {

    private final JdbcTemplate jdbc;

    public PgInboxStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    // --- events ---

    private static final String EVENT_COLUMNS = "(company_id, id, owner, source, external_id, chat_id, chat_name, chat_type, "
            + "thread_id, sender_id, sender_name, text, mentions_me, raw, priority, triage_reason, processed, handling, "
            + "occurred_at, received_at, updated_at, msg_kind, event_id, sender_type, mentions, reply_to, revised_at, "
            + "recalled_at, project_id)";
    private static final String EVENT_VALUES = "(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, "
            + "?, ?, ?, ?, ?, ?, ?, ?)";
    private static final String EVENT_UPSERT = " ON CONFLICT (company_id, id) DO UPDATE SET owner = EXCLUDED.owner,"
            + " source = EXCLUDED.source, external_id = EXCLUDED.external_id, chat_id = EXCLUDED.chat_id,"
            + " chat_name = EXCLUDED.chat_name, chat_type = EXCLUDED.chat_type, thread_id = EXCLUDED.thread_id,"
            + " sender_id = EXCLUDED.sender_id, sender_name = EXCLUDED.sender_name, text = EXCLUDED.text,"
            + " mentions_me = EXCLUDED.mentions_me, raw = EXCLUDED.raw, priority = EXCLUDED.priority,"
            + " triage_reason = EXCLUDED.triage_reason, processed = EXCLUDED.processed, handling = EXCLUDED.handling,"
            + " occurred_at = EXCLUDED.occurred_at, received_at = EXCLUDED.received_at, updated_at = EXCLUDED.updated_at,"
            + " msg_kind = EXCLUDED.msg_kind, event_id = EXCLUDED.event_id, sender_type = EXCLUDED.sender_type,"
            + " mentions = EXCLUDED.mentions, reply_to = EXCLUDED.reply_to, revised_at = EXCLUDED.revised_at,"
            + " recalled_at = EXCLUDED.recalled_at, project_id = EXCLUDED.project_id";

    private Object[] eventParams(InboxEvent e) {
        return new Object[]{TenantSchema.company(), e.id(), e.owner(), e.source(), e.externalId(), nn(e.chatId()), nn(e.chatName()),
                nn(e.chatType()), nn(e.threadId()), nn(e.senderId()), nn(e.senderName()), nn(e.text()),
                e.mentionsMe(), nn(e.raw()), e.priority().name(), nn(e.triageReason()), e.processed(),
                nn(e.handling()), PgTime.ts(e.occurredAt()), PgTime.ts(e.receivedAt()), PgTime.ts(e.updatedAt()),
                nn(e.msgKind()), nn(e.eventId()), nn(e.senderType()), nn(e.mentions()), nn(e.replyTo()),
                PgTime.ts(e.revisedAt()), PgTime.ts(e.recalledAt()), nn(e.projectId())};
    }

    private final RowMapper<InboxEvent> eventMapper = (rs, n) -> new InboxEvent(
            rs.getString("id"), rs.getString("owner"), rs.getString("source"), rs.getString("external_id"),
            emptyToNull(rs.getString("chat_id")), emptyToNull(rs.getString("chat_name")),
            emptyToNull(rs.getString("chat_type")), emptyToNull(rs.getString("thread_id")),
            emptyToNull(rs.getString("sender_id")), emptyToNull(rs.getString("sender_name")),
            nn(rs.getString("text")), rs.getBoolean("mentions_me"), emptyToNull(rs.getString("raw")),
            EventPriority.valueOf(rs.getString("priority")), emptyToNull(rs.getString("triage_reason")),
            rs.getBoolean("processed"), emptyToNull(rs.getString("handling")), PgTime.instant(rs, "occurred_at"),
            PgTime.instant(rs, "received_at"), PgTime.instant(rs, "updated_at"),
            emptyToNull(rs.getString("msg_kind")), emptyToNull(rs.getString("event_id")),
            emptyToNull(rs.getString("sender_type")), emptyToNull(rs.getString("mentions")),
            emptyToNull(rs.getString("reply_to")), PgTime.instant(rs, "revised_at"), PgTime.instant(rs, "recalled_at"),
            emptyToNull(rs.getString("project_id")));

    @Override
    public List<InboxEvent> pending(String owner, EventPriority priority, int limit) {
        return jdbc.query("SELECT * FROM inbox_event"
                        + " WHERE company_id = ? AND owner = ? AND priority = ? AND NOT processed ORDER BY received_at LIMIT ?",
                eventMapper, TenantSchema.company(), owner, priority.name(), limit);
    }

    @Override
    public List<InboxEvent> recent(String owner, int limit) {
        return jdbc.query("SELECT * FROM inbox_event WHERE company_id = ? AND owner = ? ORDER BY received_at DESC LIMIT ?",
                eventMapper, TenantSchema.company(), owner, limit);
    }

    @Override
    public List<InboxEvent> recentForProject(String projectId, int limit) {
        return jdbc.query("SELECT * FROM inbox_event"
                        + " WHERE company_id = ? AND project_id = ? ORDER BY received_at DESC LIMIT ?",
                eventMapper, TenantSchema.company(), projectId, limit);
    }

    @Override
    public List<InboxEvent> deliverable(String owner, Instant after, String afterId, int limit) {
        return jdbc.query("SELECT * FROM inbox_event"
                        + " WHERE company_id = ? AND owner = ? AND project_id IS NULL"
                        + " AND (received_at > ? OR (received_at = ? AND id > ?))"
                        + " ORDER BY received_at, id LIMIT ?",
                eventMapper, TenantSchema.company(), owner, PgTime.ts(after), PgTime.ts(after),
                afterId == null ? "" : afterId, limit);
    }

    @Override
    public List<InboxEvent> deliverableProject(String projectId, Instant after, String afterId, int limit) {
        return jdbc.query("SELECT * FROM inbox_event"
                        + " WHERE company_id = ? AND project_id = ?"
                        + " AND (received_at > ? OR (received_at = ? AND id > ?))"
                        + " ORDER BY received_at, id LIMIT ?",
                eventMapper, TenantSchema.company(), projectId, PgTime.ts(after), PgTime.ts(after),
                afterId == null ? "" : afterId, limit);
    }

    @Override
    public List<InboxEvent> export(Instant from, Instant to, String owner, int limit) {
        String base = "SELECT * FROM inbox_event"
                + " WHERE company_id = ? AND received_at >= ? AND received_at < ?";
        if (owner == null || owner.isBlank()) {
            return jdbc.query(base + " ORDER BY received_at LIMIT ?", eventMapper,
                    TenantSchema.company(), PgTime.ts(from), PgTime.ts(to), limit);
        }
        return jdbc.query(base + " AND owner = ? ORDER BY received_at LIMIT ?", eventMapper,
                TenantSchema.company(), PgTime.ts(from), PgTime.ts(to), owner, limit);
    }

    @Override
    public InboxMessagePage query(InboxMessageQuery q) {
        StringBuilder where = new StringBuilder(" WHERE company_id = ?");
        List<Object> args = new java.util.ArrayList<>();
        args.add(TenantSchema.company());
        if (q.from() != null) {
            where.append(" AND received_at >= ?");
            args.add(PgTime.ts(q.from()));
        }
        if (q.to() != null) {
            where.append(" AND received_at < ?");
            args.add(PgTime.ts(q.to()));
        }
        if (q.owner() != null && !q.owner().isBlank()) {
            where.append(" AND owner = ?");
            args.add(q.owner());
        }
        int size = Math.max(1, Math.min(q.size(), 200));
        int page = Math.max(1, q.page());
        Long total = jdbc.queryForObject("SELECT COUNT(*) FROM inbox_event" + where, Long.class, args.toArray());
        List<Object> pageArgs = new java.util.ArrayList<>(args);
        pageArgs.add(size);
        pageArgs.add((long) (page - 1) * size);
        List<InboxEvent> items = jdbc.query("SELECT * FROM inbox_event" + where
                        + " ORDER BY received_at DESC, id DESC LIMIT ? OFFSET ?",
                eventMapper, pageArgs.toArray());
        return new InboxMessagePage(items, total == null ? 0 : total, page, size);
    }

    @Override
    public Optional<InboxEvent> findEvent(String id) {
        return jdbc.query("SELECT * FROM inbox_event WHERE company_id = ? AND id = ?", eventMapper,
                TenantSchema.company(), id).stream().findFirst();
    }

    @Override
    public List<InboxEvent> findByExternal(String source, String externalId) {
        return jdbc.query("SELECT * FROM inbox_event"
                        + " WHERE company_id = ? AND source = ? AND external_id = ?",
                eventMapper, TenantSchema.company(), source, externalId);
    }

    @Override
    public boolean insertIfAbsent(InboxEvent e) {
        return jdbc.update("INSERT INTO inbox_event " + EVENT_COLUMNS + " VALUES " + EVENT_VALUES
                + " ON CONFLICT DO NOTHING", eventParams(e)) > 0;
    }

    @Override
    public void update(InboxEvent e) {
        jdbc.update("INSERT INTO inbox_event " + EVENT_COLUMNS + " VALUES " + EVENT_VALUES + EVENT_UPSERT, eventParams(e));
    }

    @Override
    public int deleteBefore(Instant cutoff) {
        return jdbc.update("DELETE FROM inbox_event WHERE company_id = ? AND received_at < ?",
                TenantSchema.company(), PgTime.ts(cutoff));
    }

    // --- to-dos ---

    private static final String TODO_COLUMNS = "(company_id, id, owner, title, detail, requester, due, event_ids, source, status, "
            + "task_id, created_at, updated_at, requirement)";
    private static final String TODO_VALUES = "(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
    private static final String TODO_UPSERT = " ON CONFLICT (company_id, id) DO UPDATE SET owner = EXCLUDED.owner,"
            + " title = EXCLUDED.title, detail = EXCLUDED.detail, requester = EXCLUDED.requester, due = EXCLUDED.due,"
            + " event_ids = EXCLUDED.event_ids, source = EXCLUDED.source, status = EXCLUDED.status,"
            + " task_id = EXCLUDED.task_id, created_at = EXCLUDED.created_at, updated_at = EXCLUDED.updated_at,"
            + " requirement = EXCLUDED.requirement";

    private Object[] todoParams(InboxTodo t) {
        return new Object[]{TenantSchema.company(), t.id(), t.owner(), nn(t.title()), nn(t.detail()), nn(t.requester()), nn(t.due()),
                nn(t.eventIds()), nn(t.source()), t.status().name(), nn(t.taskId()), PgTime.ts(t.createdAt()),
                PgTime.ts(t.updatedAt()), t.requirement()};
    }

    private final RowMapper<InboxTodo> todoMapper = (rs, n) -> new InboxTodo(
            rs.getString("id"), rs.getString("owner"), nn(rs.getString("title")), emptyToNull(rs.getString("detail")),
            emptyToNull(rs.getString("requester")), emptyToNull(rs.getString("due")), emptyToNull(rs.getString("event_ids")),
            emptyToNull(rs.getString("source")), InboxTodo.TodoStatus.valueOf(rs.getString("status")),
            emptyToNull(rs.getString("task_id")), PgTime.instant(rs, "created_at"), PgTime.instant(rs, "updated_at"),
            emptyToNull(rs.getString("requirement")));

    @Override
    public Optional<InboxTodo> find(String id) {
        return jdbc.query("SELECT * FROM inbox_todo WHERE company_id = ? AND id = ?", todoMapper,
                TenantSchema.company(), id).stream().findFirst();
    }

    @Override
    public List<InboxTodo> list(String owner) {
        return jdbc.query("SELECT * FROM inbox_todo WHERE company_id = ? AND owner = ? ORDER BY created_at DESC",
                todoMapper, TenantSchema.company(), owner);
    }

    @Override
    public List<InboxTodo> openBefore(Instant cutoff, int limit) {
        return jdbc.query("SELECT * FROM inbox_todo"
                        + " WHERE company_id = ? AND status = 'OPEN' AND updated_at < ? ORDER BY updated_at LIMIT ?",
                todoMapper, TenantSchema.company(), PgTime.ts(cutoff), limit);
    }

    @Override
    public void save(InboxTodo t) {
        jdbc.update("INSERT INTO inbox_todo " + TODO_COLUMNS + " VALUES " + TODO_VALUES + TODO_UPSERT, todoParams(t));
    }

    // --- sources ---

    // Left over and written empty: vip_names / urgent_keywords (user-set triage rules), and secret_cipher /
    // status / last_error from when each user ran their own bot (the company app's live in the connector now).
    private static final String SOURCE_COLUMNS = "(company_id, owner, type, app_id, secret_cipher, enabled, owner_external_id, "
            + "bind_code, vip_names, urgent_keywords, digest_time, timezone, secretary_agent_id, last_digest_date, "
            + "last_hourly_at, status, last_error, created_at, updated_at)";
    private static final String SOURCE_VALUES = "(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
    private static final String SOURCE_UPSERT = " ON CONFLICT (company_id, owner, type) DO UPDATE SET"
            + " app_id = EXCLUDED.app_id, secret_cipher = EXCLUDED.secret_cipher, enabled = EXCLUDED.enabled,"
            + " owner_external_id = EXCLUDED.owner_external_id, bind_code = EXCLUDED.bind_code,"
            + " vip_names = EXCLUDED.vip_names, urgent_keywords = EXCLUDED.urgent_keywords,"
            + " digest_time = EXCLUDED.digest_time, timezone = EXCLUDED.timezone,"
            + " secretary_agent_id = EXCLUDED.secretary_agent_id, last_digest_date = EXCLUDED.last_digest_date,"
            + " last_hourly_at = EXCLUDED.last_hourly_at, status = EXCLUDED.status, last_error = EXCLUDED.last_error,"
            + " created_at = EXCLUDED.created_at, updated_at = EXCLUDED.updated_at";

    private Object[] sourceParams(EventSource s) {
        return new Object[]{TenantSchema.company(), s.owner(), s.type(), nn(s.appId()), "", s.enabled(),
                nn(s.ownerExternalId()), nn(s.bindCode()), "", "", nn(s.digestTime()),
                nn(s.timezone()), nn(s.secretaryAgentId()), s.lastDigestDate() == null ? "" : s.lastDigestDate().toString(),
                PgTime.ts(s.lastHourlyAt() == null ? Instant.EPOCH : s.lastHourlyAt()), "", "",
                PgTime.ts(s.createdAt()), PgTime.ts(s.updatedAt())};
    }

    private final RowMapper<EventSource> sourceMapper = (rs, n) -> {
        String digest = rs.getString("last_digest_date");
        Instant hourly = PgTime.instant(rs, "last_hourly_at");
        return new EventSource(rs.getString("owner"), rs.getString("type"), emptyToNull(rs.getString("app_id")),
                rs.getBoolean("enabled"),
                emptyToNull(rs.getString("owner_external_id")), emptyToNull(rs.getString("bind_code")),
                emptyToNull(rs.getString("digest_time")), emptyToNull(rs.getString("timezone")),
                emptyToNull(rs.getString("secretary_agent_id")),
                digest == null || digest.isEmpty() ? null : LocalDate.parse(digest),
                hourly == null || hourly.equals(Instant.EPOCH) ? null : hourly,
                PgTime.instant(rs, "created_at"), PgTime.instant(rs, "updated_at"));
    };

    @Override
    public Optional<EventSource> find(String owner, String type) {
        return jdbc.query("SELECT * FROM event_source WHERE company_id = ? AND owner = ? AND type = ?",
                sourceMapper, TenantSchema.company(), owner, type).stream().findFirst();
    }

    @Override
    public List<EventSource> listEnabled(String type) {
        return jdbc.query("SELECT * FROM event_source WHERE company_id = ? AND type = ? AND enabled",
                sourceMapper, TenantSchema.company(), type);
    }

    @Override
    public List<EventSource> list() {
        return jdbc.query("SELECT * FROM event_source WHERE company_id = ?", sourceMapper, TenantSchema.company());
    }

    @Override
    public void save(EventSource s) {
        jdbc.update("INSERT INTO event_source " + SOURCE_COLUMNS + " VALUES " + SOURCE_VALUES + SOURCE_UPSERT, sourceParams(s));
    }

    private static String nn(String value) {
        return value == null ? "" : value;
    }

    private static String emptyToNull(String value) {
        return value == null || value.isEmpty() ? null : value;
    }
}
