package com.superagent.event;

import com.superagent.core.audit.AuditRecorder;
import com.superagent.core.inbox.EventPriority;
import com.superagent.core.inbox.InboxEvent;
import com.superagent.core.inbox.InboxEventStore;
import com.superagent.core.inbox.InboxMessagePage;
import com.superagent.core.inbox.InboxMessageQuery;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Received messages: a paged list, and an export that always leaves an audit event and refuses a backwards range. */
class InboxMessageServiceTest {

    private static final Instant AT = Instant.parse("2026-01-15T10:00:00Z");

    private static InboxEvent message(String id, String owner) {
        return message(id, owner, "你好");
    }

    private static InboxEvent message(String id, String owner, String text) {
        return new InboxEvent(id, owner, "feishu", "m-" + id, "chat-1", "项目群", "group", null, "u-1", "Ada",
                text, false, "{}", EventPriority.P2, null, false, null, AT, AT, AT, "text", "e-" + id, "user",
                null, null, null, null, null);
    }

    private final InboxEventStore events = new InboxEventStore() {
        @Override public boolean insertIfAbsent(InboxEvent e) { return false; }
        @Override public void update(InboxEvent e) { }
        @Override public List<InboxEvent> pending(String owner, EventPriority p, int limit) { return List.of(); }
        @Override public List<InboxEvent> recent(String owner, int limit) { return List.of(); }
        @Override public List<InboxEvent> deliverable(String owner, Instant after, String afterId, int limit) {
            return List.of();
        }
        @Override public List<InboxEvent> deliverableProject(String projectId, Instant after, String afterId, int limit) {
            return List.of();
        }
        @Override public List<InboxEvent> export(Instant from, Instant to, String owner, int limit) {
            return List.of(message("m1", "u1"), message("m2", "u2", "=HYPERLINK(\"http://evil\")"));
        }
        @Override public InboxMessagePage query(InboxMessageQuery q) {
            return new InboxMessagePage(List.of(message("m1", "u1")), 1, q.page(), q.size());
        }
        @Override public Optional<InboxEvent> findEvent(String id) { return Optional.empty(); }
        @Override public List<InboxEvent> findByExternal(String source, String externalId) { return List.of(); }
        @Override public int deleteBefore(Instant cutoff) { return 0; }
    };

    private final List<String> audited = new ArrayList<>();
    private final AuditRecorder audit = (actor, action, type, id, name, detail) ->
            audited.add(action + ":" + detail);

    private final InboxMessageService service = new InboxMessageService(events);

    @Test
    void aPageIsReturnedWithItsFilters() {
        InboxMessagePage page = service.page(AT, AT.plusSeconds(3600), "u1", 2, 20);

        assertThat(page.items()).extracting(InboxEvent::id).containsExactly("m1");
        assertThat(page.total()).isEqualTo(1);
        assertThat(page.page()).isEqualTo(2);
    }

    @Test
    void anExportIsCsvAndRecordedWhoeverAsked() {
        service.setAudit(audit);
        Instant from = Instant.parse("2020-01-01T00:00:00Z");
        Instant to = Instant.parse("2020-02-01T00:00:00Z");

        String csv = service.exportCsv(from, to, "u1", 100, "admin");

        assertThat(csv).startsWith("received_at,channel,chat_name,chat_type,sender_name,text,owner,project_id\n")
                .contains("\"feishu\"").contains("\"项目群\"").contains("\"u1\"").contains("\"你好\"");
        assertThat(audited).anyMatch(a -> a.startsWith("channel.export") && a.contains("owner=u1"));
        assertThatThrownBy(() -> service.exportCsv(to, from, null, 10, "admin"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void aFormulaLookingCellIsNeutralisedInTheExport() {
        String csv = service.exportCsv(Instant.parse("2020-01-01T00:00:00Z"),
                Instant.parse("2020-02-01T00:00:00Z"), null, 100, "admin");

        assertThat(csv).contains("\"'=HYPERLINK(\"\"http://evil\"\")\"").doesNotContain(",\"=HYPERLINK");
    }
}
