package com.superagent.event;

import com.superagent.core.inbox.EventPriority;
import com.superagent.core.inbox.EventSource;
import com.superagent.core.inbox.EventSourceStore;
import com.superagent.core.inbox.InboxEvent;
import com.superagent.core.inbox.InboxEventStore;
import com.superagent.core.inbox.InboxNotifyRequested;
import com.superagent.core.inbox.InboxProcessor;
import com.superagent.core.inbox.InboxTodo;
import com.superagent.core.inbox.InboxTodoStore;
import com.superagent.core.settings.SystemSettingStore;
import com.superagent.core.org.OrgDirectory;
import com.superagent.core.user.User;
import com.superagent.core.user.UserSource;
import com.superagent.core.user.UserStore;
import com.superagent.core.tenant.TenantContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class InboxServiceTest {

    @BeforeEach
    void inCompany() {
        TenantContext.set("acme");
    }

    @AfterEach
    void leaveCompany() {
        TenantContext.clear();
    }

    private static final class Events implements InboxEventStore {
        final Map<String, InboxEvent> rows = new LinkedHashMap<>();
        @Override public boolean insertIfAbsent(InboxEvent e) { return rows.putIfAbsent(e.id(), e) == null; }
        @Override public void update(InboxEvent e) { rows.put(e.id(), e); }
        @Override public List<InboxEvent> pending(String owner, EventPriority p, int limit) {
            return rows.values().stream().filter(e -> e.owner().equals(owner) && e.priority() == p && !e.processed())
                    .sorted(Comparator.comparing(InboxEvent::receivedAt)).limit(limit).toList();
        }
        @Override public List<InboxEvent> recent(String owner, int limit) { return List.copyOf(rows.values()); }
        @Override public List<InboxEvent> deliverable(String owner, Instant after, String afterId, int limit) {
            return rows.values().stream()
                    .filter(e -> e.owner().equals(owner))
                    .filter(e -> e.receivedAt().isAfter(after)
                            || (e.receivedAt().equals(after) && e.id().compareTo(afterId) > 0))
                    .sorted(Comparator.comparing(InboxEvent::receivedAt).thenComparing(InboxEvent::id))
                    .limit(limit).toList();
        }
        @Override public List<InboxEvent> deliverableProject(String projectId, Instant after, String afterId, int limit) {
            return List.of();
        }
        @Override public List<InboxEvent> export(Instant from, Instant to, String owner, int limit) {
            return List.of();
        }
        @Override public Optional<InboxEvent> findEvent(String id) { return Optional.ofNullable(rows.get(id)); }
        @Override public List<InboxEvent> findByExternal(String source, String externalId) {
            return rows.values().stream()
                    .filter(e -> e.source().equals(source) && e.externalId().equals(externalId))
                    .toList();
        }
        @Override public int deleteBefore(Instant cutoff) { return 0; }
    }

    private static final class Sources implements EventSourceStore {
        final Map<String, EventSource> rows = new HashMap<>();
        @Override public Optional<EventSource> find(String owner, String type) { return Optional.ofNullable(rows.get(owner)); }
        @Override public List<EventSource> listEnabled(String type) { return rows.values().stream().filter(EventSource::enabled).toList(); }
        @Override public List<EventSource> list() { return List.copyOf(rows.values()); }
        @Override public void save(EventSource s) { rows.put(s.owner(), s); }
    }

    /** ada reports to boss (shown as 老板 at the source); intern reports to ada. */
    private static final class Org implements OrgDirectory {
        @Override public Map<String, String> managers() { return Map.of("ada", "boss", "intern", "ada"); }
        @Override public List<String> departmentPaths(String userId) { return List.of(); }
    }

    private static final class Users implements UserStore {
        @Override public List<User> listUsers() { return List.of(); }
        @Override public Optional<User> findById(String id) { return findByUsername(id); } // ids are the names here
        @Override public Optional<User> findByUsername(String name) {
            Instant now = Instant.now();
            return Optional.of(new User(name, name, "boss".equals(name) ? "老板" : null, Set.of("USER"), true,
                    null, null, null, UserSource.LOCAL, now, now));
        }
        @Override public Optional<User> findByPhone(String phone) { return Optional.empty(); }
        @Override public Optional<User> findByExternalId(String id) { return Optional.empty(); }
        @Override public User save(User u) { return u; }
        @Override public void delete(String id) { }
    }

    private static final class Recorder implements InboxProcessor {
        final List<String> calls = new ArrayList<>();
        @Override public Result process(EventSource s, EventPriority w, List<InboxEvent> batch) {
            calls.add(w + ":" + batch.size());
            return new Result(w == EventPriority.P0 ? "紧急" : null);
        }
    }

    private static final class Todos implements InboxTodoStore {
        @Override public void save(InboxTodo t) { }
        @Override public Optional<InboxTodo> find(String id) { return Optional.empty(); }
        @Override public List<InboxTodo> list(String owner) { return List.of(); }
    }

    private static EventSource source() {
        Instant now = Instant.now();
        return new EventSource("ada", EventSource.FEISHU, "cli", true, "ou_ada", null,
                "09:00", "Asia/Shanghai", null, null, null, now, now);
    }

    private static InboxEvent msg(String id, String chatType, boolean mentionsMe, String sender, String text) {
        Instant now = Instant.now();
        return new InboxEvent(id, "ada", "feishu", id, "c", "群", chatType, null, "ou_" + sender, sender, text,
                mentionsMe, null, EventPriority.P2, null, false, null, now, now, now);
    }

    @Test
    void triagesLikeAPersonWhoKnowsTheOrgChart() {
        InboxService inbox = new InboxService(null, new Events(), new Sources(), new Recorder(), new Org(), new Users(), 30);
        Map<String, String> people = inbox.people("ada");
        assertThat(people).containsEntry("老板", "上级").containsEntry("boss", "上级").containsEntry("intern", "下属");
        assertThat(TriageRules.triage(msg("1", "p2p", true, "老板", "看下这个"), false, false, people).priority()).isEqualTo(EventPriority.P0);
        assertThat(TriageRules.triage(msg("2", "group", true, "同事", "线上故障了 @我"), false, false, people).priority()).isEqualTo(EventPriority.P0);
        assertThat(TriageRules.triage(msg("3", "group", false, "同事", "紧急！"), false, false, people).priority())
                .isEqualTo(EventPriority.P2); // someone else's urgency in a group isn't mine
        assertThat(TriageRules.triage(msg("4", "p2p", true, "同事", "帮忙看个 PR"), false, false, people).priority()).isEqualTo(EventPriority.P1);
        assertThat(TriageRules.triage(msg("5", "group", false, "同事", "收到"), false, false, people).priority()).isEqualTo(EventPriority.IGNORE);
        assertThat(TriageRules.triage(msg("6", "group", false, "CI", "构建失败"), false, true, people).priority()).isEqualTo(EventPriority.IGNORE);
        assertThat(TriageRules.triage(msg("7", "group", false, "我", "我来处理"), true, false, people).priority()).isEqualTo(EventPriority.IGNORE);
    }

    @Test
    void aRecallMarksEveryStoredCopyInPlace() {
        Events events = new Events();
        InboxService inbox = new InboxService(null, events, new Sources(), new Recorder(), new Org(), new Users(), 30);
        Instant now = Instant.now();
        events.rows.put("m1", msg("m1", "group", false, "同事", "旧消息"));
        events.rows.put("m1-2", new InboxEvent("m1-2", "ada", "feishu", "m1", "c", "群", "group", null,
                "ou_同事", "同事", "旧消息", false, null, EventPriority.P2, null, false, null, now, now, now));
        events.rows.put("m2", msg("m2", "group", false, "同事", "另一条"));

        assertThat(inbox.markRecalled("feishu", "m1", now)).isEqualTo(2);
        assertThat(events.rows.get("m1").recalledAt()).isEqualTo(now);
        assertThat(events.rows.get("m1-2").recalledAt()).isEqualTo(now);
        assertThat(events.rows.get("m2").recalledAt()).isNull();
        assertThat(inbox.markRecalled("feishu", "m1", now.plusSeconds(1))).isZero(); // already marked
    }

    @Test
    void urgentRunsAtOnceAndQuietConversationsAreHandledTogether() {
        Events events = new Events();
        Sources sources = new Sources();
        Recorder processor = new Recorder();
        sources.save(source());
        InboxService inbox = new InboxService(null, events, sources, processor, new Org(), new Users(), 30);
        List<String> pushed = new ArrayList<>();
        inbox.registerNotifier(EventSource.FEISHU, (s, text) -> pushed.add(text));

        // 08:00 local: the messages arrive now, so the time a tick sees lines up with them.
        Instant eight = ZonedDateTime.of(2026, 11, 5, 8, 0, 0, 0, ZoneId.of("Asia/Shanghai")).toInstant();
        inbox.useClock(() -> eight);
        inbox.ingest(sources.rows.get("ada"), msg("a", "p2p", true, "老板", "今天必须上线"), false, false);
        inbox.ingest(sources.rows.get("ada"), msg("a", "p2p", true, "老板", "今天必须上线"), false, false); // redelivery
        inbox.ingest(sources.rows.get("ada"), msg("b", "p2p", true, "同事", "帮忙 review"), false, false);
        inbox.ingest(sources.rows.get("ada"), msg("c", "group", false, "同事", "周五团建"), false, false);
        assertThat(events.rows).hasSize(3);

        // Urgent goes at once; the P1 conversation just got a message, so it is not handed over yet.
        inbox.tick(eight);
        assertThat(processor.calls).containsExactly("P0:1");
        assertThat(pushed).containsExactly("紧急");
        inbox.tick(eight.plusSeconds(600)); // 08:10: still talking
        assertThat(processor.calls).hasSize(1);

        // 08:31: the conversation has been quiet for 30 minutes — hand its messages over as one batch.
        inbox.tick(eight.plusSeconds(31 * 60));
        assertThat(processor.calls).containsExactly("P0:1", "P1:1");
        inbox.tick(eight.plusSeconds(31 * 60 + 60));
        assertThat(processor.calls).hasSize(2); // nothing pending

        inbox.tick(eight.plusSeconds(3600 + 60)); // 09:01: digest
        assertThat(processor.calls).containsExactly("P0:1", "P1:1", "P2:1");
        assertThat(sources.rows.get("ada").lastDigestDate()).isEqualTo(LocalDate.of(2026, 11, 5));
        inbox.tick(eight.plusSeconds(3600 + 120));
        assertThat(processor.calls).hasSize(3); // once a day

        // SuperAgent asks to tell the owner something: it goes out through their source, and is kept as sent.
        List<com.superagent.core.notify.NotificationLog> kept = new ArrayList<>();
        inbox.setNotificationLog(new com.superagent.core.notify.NotificationLogStore() {
            @Override public void save(com.superagent.core.notify.NotificationLog n) { kept.add(n); }
            @Override public java.util.Optional<com.superagent.core.notify.NotificationLog> find(String id) {
                return kept.stream().filter(n -> n.id().equals(id)).findFirst();
            }
            @Override public List<com.superagent.core.notify.NotificationLog> recent(String owner, int limit) { return kept; }
        });
        inbox.onNotify(new InboxNotifyRequested("ada", "老板在等你回复"));
        assertThat(pushed).containsExactly("紧急", "老板在等你回复");
        assertThat(kept).extracting(com.superagent.core.notify.NotificationLog::status)
                .endsWith(com.superagent.core.notify.NotificationLog.SENT);
        assertThat(kept).extracting(com.superagent.core.notify.NotificationLog::channel).contains("feishu");
        assertThat(events.rows.values()).filteredOn(InboxEvent::processed).extracting(InboxEvent::handling)
                .containsOnly("delivered");
    }

    private static SystemSettingStore settings(Map<String, String> values) {
        return new SystemSettingStore() {
            @Override public Map<String, String> all() { return values; }
            @Override public void put(String key, String value) { values.put(key, value); }
        };
    }

    private static InboxService inboxWithDigest(Events events, Sources sources, Map<String, String> values,
                                                Instant at) {
        InboxService inbox = new InboxService(null, events, sources, new Recorder(), new Org(), new Users(), 30);
        inbox.setSettings(settings(values));
        inbox.useClock(() -> at);
        inbox.setDigest(new InboxDigestService(events, new Todos(), () -> at));
        return inbox;
    }

    @Test
    void theDigestIsNotPushedByDefault() {
        Events events = new Events();
        Sources sources = new Sources();
        sources.save(source());
        Map<String, String> values = new HashMap<>();
        InboxService inbox = inboxWithDigest(events, sources, values, Instant.now());
        List<String> pushed = new ArrayList<>();
        inbox.registerNotifier(EventSource.FEISHU, (s, text) -> pushed.add(text));

        Instant eight = ZonedDateTime.of(2026, 11, 5, 8, 0, 0, 0, ZoneId.of("Asia/Shanghai")).toInstant();
        inbox.useClock(() -> eight);
        inbox.ingest(sources.rows.get("ada"), msg("c", "group", false, "同事", "周五团建"), false, false);
        inbox.tick(eight.plusSeconds(3600 + 60)); // 09:01, digest time

        assertThat(pushed).isEmpty();
    }

    @Test
    void theDigestIsPushedOnceWhenEnabled() {
        Events events = new Events();
        Sources sources = new Sources();
        sources.save(source());
        Map<String, String> values = new HashMap<>();
        values.put(com.superagent.core.inbox.InboxSettings.DIGEST_PUSH, "true");
        Instant eight = ZonedDateTime.of(2026, 11, 5, 8, 0, 0, 0, ZoneId.of("Asia/Shanghai")).toInstant();
        InboxService inbox = inboxWithDigest(events, sources, values, eight);
        List<String> pushed = new ArrayList<>();
        inbox.registerNotifier(EventSource.FEISHU, (s, text) -> pushed.add(text));

        inbox.ingest(sources.rows.get("ada"), msg("c", "group", false, "同事", "周五团建"), false, false);
        inbox.tick(eight.plusSeconds(3600 + 60));

        assertThat(pushed).hasSize(1);
        assertThat(pushed.get(0)).contains("今日简报").contains("周五团建");

        inbox.tick(eight.plusSeconds(3600 + 120));
        assertThat(pushed).hasSize(1); // once a day
    }

    @Test
    void aMondayDigestCarriesTheWeeklyRuleSuggestions() {
        Events events = new Events();
        Sources sources = new Sources();
        sources.save(source());
        Map<String, String> values = new HashMap<>();
        values.put(com.superagent.core.inbox.InboxSettings.DIGEST_PUSH, "true");
        Instant monday = ZonedDateTime.of(2026, 11, 9, 8, 0, 0, 0, ZoneId.of("Asia/Shanghai")).toInstant();
        InboxService inbox = inboxWithDigest(events, sources, values, monday);
        InboxRuleSuggestions suggestions = mock(InboxRuleSuggestions.class);
        when(suggestions.weekly("ada")).thenReturn(new com.superagent.api.inbox.RuleSuggestionWeeklyDto(
                monday.minusSeconds(7 * 24 * 3600), monday, 2,
                List.of(new com.superagent.api.inbox.RuleSuggestionDto("source", "feishu", 3, "建议屏蔽飞书")),
                "【规则建议 · 本周】\n近 7 天收到 2 次更正。"));
        inbox.setRuleSuggestions(suggestions);
        List<String> pushed = new ArrayList<>();
        inbox.registerNotifier(EventSource.FEISHU, (s, text) -> pushed.add(text));
        inbox.ingest(sources.rows.get("ada"), msg("c", "group", false, "同事", "周五团建"), false, false);

        inbox.tick(monday.plusSeconds(3600 + 60));

        verify(suggestions).weekly("ada");
        assertThat(pushed).hasSize(1);
        assertThat(pushed.get(0)).contains("今日简报").contains("规则建议").contains("近 7 天收到 2 次更正");
    }
}
