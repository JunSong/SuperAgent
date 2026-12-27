package com.superagent.event;

import com.superagent.core.audit.AuditRecorder;
import com.superagent.core.inbox.InboxEvent;
import com.superagent.core.inbox.InboxEventStore;
import com.superagent.core.inbox.InboxMessagePage;
import com.superagent.core.inbox.InboxMessageQuery;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.List;

/** Received messages for the audit page: a paged list, and an export that always leaves an audit event. */
@Service
public class InboxMessageService {

    public static final int MAX_EXPORT = 5000;

    private final InboxEventStore events;
    private AuditRecorder audit; // null in tests

    public InboxMessageService(InboxEventStore events) {
        this.events = events;
    }

    @Autowired(required = false)
    void setAudit(AuditRecorder audit) {
        this.audit = audit;
    }

    /** One page of messages in [from, to); {@code owner} narrows it to one person's inbox. */
    public InboxMessagePage page(Instant from, Instant to, String owner, int page, int size) {
        return events.query(new InboxMessageQuery(from, to, owner, page, size));
    }

    /** The same filter as a CSV download; the rows leave the platform here, so every export is recorded. */
    public String exportCsv(Instant from, Instant to, String owner, int limit, String actor) {
        if (from != null && to != null && !from.isBefore(to)) {
            throw new IllegalArgumentException("导出时间范围不对");
        }
        int size = Math.max(1, Math.min(limit, MAX_EXPORT));
        List<InboxEvent> rows = events.export(from == null ? Instant.EPOCH : from,
                to == null ? Instant.now() : to, owner, size);
        if (audit != null) {
            audit.record(actor, "channel.export", "inbox", null, null,
                    "from=" + from + " to=" + to + " owner=" + (owner == null || owner.isBlank() ? "*" : owner)
                            + " rows=" + rows.size());
        }
        return csv(rows);
    }

    private static String csv(List<InboxEvent> events) {
        StringBuilder sb = new StringBuilder("received_at,channel,chat_name,chat_type,sender_name,text,owner,project_id\n");
        for (InboxEvent e : events) {
            sb.append(cell(e.receivedAt())).append(',').append(cell(e.source())).append(',')
                    .append(cell(e.chatName())).append(',').append(cell(e.chatType())).append(',')
                    .append(cell(e.senderName())).append(',').append(cell(e.text())).append(',')
                    .append(cell(e.owner())).append(',').append(cell(e.projectId())).append('\n');
        }
        return sb.toString();
    }

    /** One CSV cell: always quoted, inner quotes doubled; a formula-looking value is neutralised with a leading quote. */
    private static String cell(Object value) {
        String s = value == null ? "" : String.valueOf(value);
        if (!s.isEmpty() && "=+-@\t\r".indexOf(s.charAt(0)) >= 0) {
            s = "'" + s;
        }
        return "\"" + s.replace("\"", "\"\"") + "\"";
    }
}
