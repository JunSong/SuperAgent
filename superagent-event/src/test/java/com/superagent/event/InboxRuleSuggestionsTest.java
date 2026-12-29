package com.superagent.event;

import com.superagent.api.inbox.RuleSuggestionDto;
import com.superagent.api.inbox.RuleSuggestionWeeklyDto;
import com.superagent.core.inbox.InboxSettings;
import com.superagent.core.inbox.EventCluster;
import com.superagent.core.inbox.EventClusterStore;
import com.superagent.core.inbox.EventDecision;
import com.superagent.core.inbox.EventDecisionStore;
import com.superagent.core.inbox.EventLinkStore;
import com.superagent.core.inbox.EventPriority;
import com.superagent.core.inbox.EventSource;
import com.superagent.core.inbox.InboxEvent;
import com.superagent.core.inbox.InboxEventStore;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/** The same source filed away as noise again and again becomes a suggestion to block it. */
class InboxRuleSuggestionsTest {

    private static final Instant NOW = Instant.parse("2026-11-05T02:00:00Z");

    private final Map<String, EventCluster> clusters = new LinkedHashMap<>();
    private final List<EventDecision> decisions = new ArrayList<>();
    private final Set<String> links = new LinkedHashSet<>();
    private final Map<String, InboxEvent> events = new LinkedHashMap<>();

    private final EventClusterStore clusterStore = new EventClusterStore() {
        @Override public Optional<EventCluster> find(String key) { return Optional.empty(); }
        @Override public Optional<EventCluster> findById(String id) {
            return clusters.values().stream().filter(c -> c.id().equals(id)).findFirst();
        }
        @Override public EventCluster save(EventCluster c) { clusters.put(c.id(), c); return c; }
        @Override public List<EventCluster> byOwner(String owner, int limit) {
            return clusters.values().stream().filter(c -> owner.equals(c.owner())).limit(limit).toList();
        }
        @Override public List<EventCluster> byProject(String projectId, int limit) { return List.of(); }
    };

    private final EventDecisionStore decisionStore = new EventDecisionStore() {
        @Override public void add(EventDecision d) { decisions.add(d); }
        @Override public List<EventDecision> byCluster(String clusterId, int limit) {
            return decisions.stream().filter(d -> d.clusterId().equals(clusterId)).limit(limit).toList();
        }
    };

    private final EventLinkStore linkStore = new EventLinkStore() {
        @Override public boolean link(String clusterId, String linkType, String target) {
            return links.add(clusterId + "|" + linkType + "|" + target);
        }
        @Override public boolean unlink(String clusterId, String linkType, String target) {
            return links.remove(clusterId + "|" + linkType + "|" + target);
        }
        @Override public List<String> targets(String clusterId, String linkType) {
            String prefix = clusterId + "|" + linkType + "|";
            return links.stream().filter(l -> l.startsWith(prefix)).map(l -> l.substring(prefix.length())).toList();
        }
    };

    private final InboxEventStore eventStore = new InboxEventStore() {
        @Override public boolean insertIfAbsent(InboxEvent e) { events.put(e.id(), e); return true; }
        @Override public void update(InboxEvent e) { events.put(e.id(), e); }
        @Override public List<InboxEvent> pending(String owner, EventPriority p, int limit) { return List.of(); }
        @Override public List<InboxEvent> recent(String owner, int limit) { return List.copyOf(events.values()); }
        @Override public List<InboxEvent> deliverable(String owner, Instant a, String id, int limit) { return List.of(); }
        @Override public List<InboxEvent> deliverableProject(String p, Instant a, String id, int limit) { return List.of(); }
        @Override public List<InboxEvent> export(Instant f, Instant t, String o, int limit) { return List.of(); }
        @Override public Optional<InboxEvent> findEvent(String id) { return Optional.ofNullable(events.get(id)); }
        @Override public List<InboxEvent> findByExternal(String s, String id) { return List.of(); }
        @Override public int deleteBefore(Instant at) { return 0; }
    };

    private final Map<String, String> settings = new LinkedHashMap<>();

    private final InboxRuleSuggestions suggestions = new InboxRuleSuggestions(clusterStore, decisionStore,
            linkStore, eventStore, settingsProvider());

    {
        suggestions.useClock(() -> NOW);
    }

    @SuppressWarnings("unchecked")
    private org.springframework.beans.factory.ObjectProvider<com.superagent.core.settings.SystemSettingStore>
            settingsProvider() {
        com.superagent.core.settings.SystemSettingStore store =
                org.mockito.Mockito.mock(com.superagent.core.settings.SystemSettingStore.class);
        org.mockito.Mockito.when(store.all()).thenReturn(settings);
        org.springframework.beans.factory.ObjectProvider<com.superagent.core.settings.SystemSettingStore> provider =
                org.mockito.Mockito.mock(org.springframework.beans.factory.ObjectProvider.class);
        org.mockito.Mockito.when(provider.getIfAvailable()).thenReturn(store);
        return provider;
    }

    private void noise(String index, String source) {
        noiseAt(index, source, NOW.minusSeconds(3600), "促销消息");
    }

    private void noiseAt(String index, String source, Instant decidedAt, String text) {
        EventCluster c = clusterStore.save(EventCluster.open("k" + index, EventCluster.USER, "ada", null,
                "话题" + index, NOW));
        EventDecision d = new EventDecision("d" + index, c.id(), "feedback", "noise", 1.0, "促销",
                EventDecision.BY_HUMAN, decidedAt);
        decisionStore.add(d);
        linkStore.link(c.id(), "message", "m" + index);
        events.put("m" + index, new InboxEvent("m" + index, "ada", source, "x" + index, "c1", "群" + index, "group",
                null, "u1", "某人", text, false, null, EventPriority.P2, "理由", false, null, NOW, NOW, NOW,
                "text", null, "user", null, null, null, null, null));
    }

    private void machine(String clusterKey, String action, double confidence, String by, String reason) {
        EventCluster cluster = clusters.values().stream()
                .filter(c -> clusterKey.equals(c.clusterKey())).findFirst().orElseThrow();
        decisions.add(new EventDecision("m" + cluster.id(), cluster.id(), "decide", action, confidence, reason, by,
                NOW.minusSeconds(1800)));
    }

    @Test
    void threeNoiseCorrectionsOnASourceSuggestBlockingIt() {
        noise("1", EventSource.FEISHU);
        noise("2", EventSource.FEISHU);
        noise("3", EventSource.FEISHU);

        List<RuleSuggestionDto> sources = suggestions.list("ada").stream()
                .filter(s -> "source".equals(s.kind())).toList();

        assertThat(sources).hasSize(1);
        assertThat(sources.get(0).value()).isEqualTo(EventSource.FEISHU);
        assertThat(sources.get(0).count()).isEqualTo(3);
        assertThat(sources.get(0).suggestion()).contains("屏蔽来源");
    }

    @Test
    void twoCorrectionsAreNotEnough() {
        noise("1", EventSource.DINGTALK);
        noise("2", EventSource.DINGTALK);

        assertThat(suggestions.list("ada")).isEmpty();
    }

    @Test
    void machineDecisionsDoNotCount() {
        noise("1", EventSource.FEISHU);
        EventCluster c = clusterStore.save(EventCluster.open("k9", EventCluster.USER, "ada", null, "话题", NOW));
        decisionStore.add(new EventDecision("d9", c.id(), "triage", "ignore", 1.0, "规则",
                EventDecision.BY_RULE, NOW));

        assertThat(suggestions.list("ada")).isEmpty();
    }

    @Test
    void aWordThatKeepsShowingUpInNoiseSuggestsBlockingIt() {
        noise("1", EventSource.FEISHU);
        noise("2", EventSource.FEISHU);
        noise("3", EventSource.FEISHU);

        RuleSuggestionDto keyword = suggestions.list("ada").stream()
                .filter(s -> "keyword".equals(s.kind())).findFirst().orElseThrow();

        assertThat(keyword.value()).isEqualTo("促销");
        assertThat(keyword.count()).isEqualTo(3);
        assertThat(keyword.suggestion()).contains("屏蔽关键词");
    }

    @Test
    void aKeywordAlreadyBlockedIsNotSuggestedAgain() {
        settings.put(com.superagent.core.inbox.InboxSettings.BLOCKED_KEYWORDS, "促销");
        noise("1", EventSource.FEISHU);
        noise("2", EventSource.FEISHU);
        noise("3", EventSource.FEISHU);

        assertThat(suggestions.list("ada")).extracting(RuleSuggestionDto::kind).doesNotContain("keyword");
    }

    @Test
    void noiseOutsideWorkingHoursSuggestsADoNotDisturbWindow() {
        Instant lateEvening = Instant.parse("2026-11-04T14:00:00Z"); // 22:00 in Asia/Shanghai
        noiseAt("1", EventSource.FEISHU, lateEvening, "促销消息");
        noiseAt("2", EventSource.FEISHU, lateEvening, "促销消息");
        noiseAt("3", EventSource.FEISHU, lateEvening, "促销消息");

        RuleSuggestionDto dnd = suggestions.list("ada").stream()
                .filter(s -> "dnd".equals(s.kind())).findFirst().orElseThrow();

        assertThat(dnd.value()).isEqualTo("19:00-09:00");
        assertThat(dnd.count()).isEqualTo(3);
    }

    @Test
    void aDoNotDisturbWindowAlreadySetIsNotSuggested() {
        settings.put(com.superagent.core.inbox.InboxSettings.DND_START, "19:00");
        settings.put(com.superagent.core.inbox.InboxSettings.DND_END, "09:00");
        Instant lateEvening = Instant.parse("2026-11-04T14:00:00Z");
        noiseAt("1", EventSource.FEISHU, lateEvening, "促销消息");
        noiseAt("2", EventSource.FEISHU, lateEvening, "促销消息");
        noiseAt("3", EventSource.FEISHU, lateEvening, "促销消息");

        assertThat(suggestions.list("ada")).extracting(RuleSuggestionDto::kind).doesNotContain("dnd");
    }

    @Test
    void confidentModelDecisionsLaterMarkedAsNoiseSuggestRaisingTheThreshold() {
        noise("1", EventSource.FEISHU);
        noise("2", EventSource.FEISHU);
        noise("3", EventSource.FEISHU);
        machine("k1", EventDecision.NOTIFY, 0.7, EventDecision.BY_MODEL, "模型判断");
        machine("k2", EventDecision.RECORD, 0.6, EventDecision.BY_MODEL, "模型判断");
        machine("k3", EventDecision.TODO, 0.55, EventDecision.BY_MODEL, "模型判断");

        RuleSuggestionDto threshold = suggestions.list("ada").stream()
                .filter(s -> "threshold".equals(s.kind())).findFirst().orElseThrow();

        assertThat(threshold.value()).isEqualTo("0.75");
        assertThat(threshold.count()).isEqualTo(3);
        assertThat(threshold.suggestion()).contains("动作门槛").contains("0.70");
    }

    @Test
    void aThresholdAlreadyHighEnoughIsNotSuggestedAgain() {
        settings.put(InboxSettings.ACTION_THRESHOLD, "0.9");
        noise("1", EventSource.FEISHU);
        noise("2", EventSource.FEISHU);
        noise("3", EventSource.FEISHU);
        machine("k1", EventDecision.NOTIFY, 0.7, EventDecision.BY_MODEL, "模型判断");
        machine("k2", EventDecision.NOTIFY, 0.7, EventDecision.BY_MODEL, "模型判断");
        machine("k3", EventDecision.NOTIFY, 0.7, EventDecision.BY_MODEL, "模型判断");

        assertThat(suggestions.list("ada")).extracting(RuleSuggestionDto::kind).doesNotContain("threshold");
    }

    @Test
    void ignoreOrAlreadyFallenBackDecisionsDoNotRaiseTheThreshold() {
        noise("1", EventSource.FEISHU);
        noise("2", EventSource.FEISHU);
        noise("3", EventSource.FEISHU);
        machine("k1", EventDecision.IGNORE, 0.9, EventDecision.BY_MODEL, "模型判断");
        machine("k2", EventDecision.NOTIFY, 0.9, EventDecision.BY_MODEL, "置信度 0.9 低于门槛 0.95，按优先级兜底");
        machine("k3", EventDecision.RECORD, 0.6, EventDecision.BY_RULE, "规则兜底");

        assertThat(suggestions.list("ada")).extracting(RuleSuggestionDto::kind).doesNotContain("threshold");
    }

    @Test
    void weeklySummaryCountsRecentCorrectionsAndCarriesTheSuggestions() {
        noise("1", EventSource.FEISHU);
        noise("2", EventSource.FEISHU);
        noise("3", EventSource.FEISHU);

        RuleSuggestionWeeklyDto weekly = suggestions.weekly("ada");

        assertThat(weekly.since()).isEqualTo(NOW.minusSeconds(7 * 24 * 3600));
        assertThat(weekly.until()).isEqualTo(NOW);
        assertThat(weekly.corrections()).isEqualTo(3);
        assertThat(weekly.suggestions()).extracting(RuleSuggestionDto::kind).contains("source", "keyword");
        assertThat(weekly.text()).contains("规则建议 · 本周").contains("3 次更正").contains("屏蔽来源");
    }
}
