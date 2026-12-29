package com.superagent.event;

import com.superagent.api.inbox.RuleSuggestionDto;
import com.superagent.api.inbox.RuleSuggestionWeeklyDto;
import com.superagent.core.inbox.EventCluster;
import com.superagent.core.inbox.EventClusterStore;
import com.superagent.core.inbox.EventDecision;
import com.superagent.core.inbox.EventDecisionStore;
import com.superagent.core.inbox.EventLinkStore;
import com.superagent.core.inbox.InboxEvent;
import com.superagent.core.inbox.InboxEventStore;
import com.superagent.core.inbox.InboxSettings;
import com.superagent.core.settings.SystemSettingStore;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Suggestions made from what a person corrected: when the same source keeps being marked as noise, propose blocking
 * it; when the same word keeps showing up in what they file away, propose blocking the word; when the noise keeps
 * arriving outside working hours, propose a do-not-disturb window. It only suggests — an administrator still decides
 * in the inbox settings.
 */
@Service
public class InboxRuleSuggestions {

    static final int CLUSTERS = 300;
    private static final Duration WINDOW = Duration.ofDays(30);
    private static final int THRESHOLD = 3;
    /** Machine decisions that the action threshold can suppress; ignore already filters and is not a false action. */
    private static final Set<String> THRESHOLD_ACTIONS = Set.of(EventDecision.NOTIFY, EventDecision.RECORD,
            EventDecision.TODO, EventDecision.REQUIREMENT);
    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    private static final LocalTime WORK_START = LocalTime.of(9, 0);
    private static final LocalTime WORK_END = LocalTime.of(19, 0);
    private static final Pattern ASCII_TERM = Pattern.compile("[A-Za-z][A-Za-z0-9_-]{2,}");
    /** Words that say nothing about what a message is about. */
    private static final Set<String> STOP = Set.of("好的", "收到", "谢谢", "可以", "没事", "哈哈", "我们", "你们", "他们",
            "什么", "怎么", "这个", "那个", "已经", "一下", "现在", "今天", "明天", "后续", "大家", "辛苦",
            "消息", "通知", "文件", "时间", "处理", "问题",
            "the", "and", "for", "with", "you", "this", "that");

    private final EventClusterStore clusters;
    private final EventDecisionStore decisions;
    private final EventLinkStore links;
    private final InboxEventStore events;
    private final ObjectProvider<SystemSettingStore> settings;
    private Supplier<Instant> clock = Instant::now;

    public InboxRuleSuggestions(EventClusterStore clusters, EventDecisionStore decisions, EventLinkStore links,
                                InboxEventStore events, ObjectProvider<SystemSettingStore> settings) {
        this.clusters = clusters;
        this.decisions = decisions;
        this.links = links;
        this.events = events;
        this.settings = settings;
    }

    void useClock(Supplier<Instant> clock) {
        this.clock = clock;
    }

    /** Rules worth considering for this person, most evidence first. */
    public List<RuleSuggestionDto> list(String owner) {
        Instant since = clock.get().minus(WINDOW);
        Map<String, Integer> noiseBySource = new LinkedHashMap<>();
        Map<String, Integer> noiseByWord = new LinkedHashMap<>();
        int nightNoise = 0;
        int thresholdNoise = 0;
        double highestWrongConfidence = -1;
        for (EventCluster cluster : clusters.byOwner(owner, CLUSTERS)) {
            List<EventDecision> all = decisions.byCluster(cluster.id(), 200);
            List<EventDecision> noise = all.stream()
                    .filter(d -> EventDecision.BY_HUMAN.equals(d.by()) && "noise".equals(d.action()))
                    .filter(d -> d.createdAt() == null || !d.createdAt().isBefore(since))
                    .toList();
            if (noise.isEmpty()) {
                continue;
            }
            String source = sourceOf(cluster);
            if (source != null && !blocked(com.superagent.core.inbox.InboxSettings.BLOCKED_SOURCES, source)) {
                noiseBySource.merge(source, noise.size(), Integer::sum);
            }
            for (String word : words(latestText(cluster))) {
                noiseByWord.merge(word, 1, Integer::sum);
            }
            nightNoise += noise.stream().filter(d -> d.createdAt() != null && offHours(d.createdAt())).count();
            double machine = all.stream()
                    .filter(d -> EventDecision.BY_MODEL.equals(d.by()) && "decide".equals(d.stage()))
                    .filter(d -> THRESHOLD_ACTIONS.contains(d.action()))
                    .filter(d -> d.reason() == null || !d.reason().contains("低于门槛"))
                    .mapToDouble(EventDecision::confidence)
                    .filter(c -> c > 0 && c < 1)
                    .max().orElse(-1);
            if (machine > highestWrongConfidence) {
                highestWrongConfidence = machine;
            }
            if (machine >= 0) {
                thresholdNoise += noise.size();
            }
        }
        List<RuleSuggestionDto> out = new ArrayList<>();
        noiseBySource.forEach((source, count) -> {
            if (count >= THRESHOLD) {
                out.add(new RuleSuggestionDto("source", source, count,
                        "「" + com.superagent.core.inbox.EventSource.label(source) + "」近 30 天被标为噪音 "
                                + count + " 次，可以考虑加入屏蔽来源"));
            }
        });
        noiseByWord.forEach((word, count) -> {
            if (count >= THRESHOLD && !blocked(com.superagent.core.inbox.InboxSettings.BLOCKED_KEYWORDS, word)) {
                out.add(new RuleSuggestionDto("keyword", word, count,
                        "「" + word + "」在你标为噪音的 " + count + " 个会话里出现，可以考虑加入屏蔽关键词"));
            }
        });
        if (nightNoise >= THRESHOLD && !hasDnd()) {
            out.add(new RuleSuggestionDto("dnd", "19:00-09:00", nightNoise,
                    "近 30 天有 " + nightNoise + " 次标为噪音发生在 19:00–09:00，可以考虑设置免打扰时段"));
        }
        if (thresholdNoise >= THRESHOLD && highestWrongConfidence > 0) {
            double suggested = Math.min(1.0, Math.ceil((highestWrongConfidence + 0.0001) / 0.05) * 0.05);
            if (suggested > currentThreshold() + 0.0001) {
                String confidence = String.format(Locale.ROOT, "%.2f", highestWrongConfidence);
                String value = String.format(Locale.ROOT, "%.2f", suggested);
                out.add(new RuleSuggestionDto("threshold", value, thresholdNoise,
                        "近 30 天有 " + thresholdNoise + " 次机器判断被标为噪音（最高置信度 " + confidence
                                + "），可以考虑把动作门槛提高到 " + value));
            }
        }
        out.sort((a, b) -> Integer.compare(b.count(), a.count()));
        return out;
    }

    /** Last seven days' corrections plus the rules currently worth considering, with text ready to send. */
    public RuleSuggestionWeeklyDto weekly(String owner) {
        Instant now = clock.get();
        Instant since = now.minus(Duration.ofDays(7));
        int corrections = 0;
        for (EventCluster cluster : clusters.byOwner(owner, CLUSTERS)) {
            corrections += (int) decisions.byCluster(cluster.id(), 200).stream()
                    .filter(d -> EventDecision.BY_HUMAN.equals(d.by()))
                    .filter(d -> d.createdAt() == null || !d.createdAt().isBefore(since))
                    .count();
        }
        List<RuleSuggestionDto> list = list(owner);
        StringBuilder text = new StringBuilder("【规则建议 · 本周】\n");
        text.append(corrections == 0 ? "近 7 天没有收到更正。" : "近 7 天收到 " + corrections + " 次更正。");
        if (list.isEmpty()) {
            text.append("\n目前没有新的规则建议。");
        } else {
            text.append("\n以下规则值得考虑：");
            for (RuleSuggestionDto s : list) {
                text.append("\n- ").append(s.suggestion()).append("（").append(s.count()).append(" 次）");
            }
        }
        return new RuleSuggestionWeeklyDto(since, now, corrections, list, text.toString());
    }

    private double currentThreshold() {
        SystemSettingStore store = settings.getIfAvailable();
        return store == null ? 0 : InboxSettings.actionThreshold(store.all());
    }

    private boolean blocked(String key, String value) {
        SystemSettingStore store = settings.getIfAvailable();
        if (store == null) {
            return false;
        }
        return InboxSettings.csv(store.all(), key).stream().anyMatch(v -> v.equalsIgnoreCase(value));
    }

    private boolean hasDnd() {
        SystemSettingStore store = settings.getIfAvailable();
        if (store == null) {
            return false;
        }
        Map<String, String> all = store.all();
        String start = all.get(InboxSettings.DND_START);
        String end = all.get(InboxSettings.DND_END);
        return start != null && !start.isBlank() && end != null && !end.isBlank();
    }

    private static boolean offHours(Instant at) {
        LocalTime time = at.atZone(ZONE).toLocalTime();
        return time.isBefore(WORK_START) || !time.isBefore(WORK_END);
    }

    /** Words worth suggesting: English terms and Chinese two-character ones, minus the ones that say nothing. */
    static Set<String> words(String text) {
        if (text == null || text.isBlank()) {
            return Set.of();
        }
        Set<String> out = new LinkedHashSet<>();
        Matcher ascii = ASCII_TERM.matcher(text);
        while (ascii.find()) {
            String term = ascii.group().toLowerCase(Locale.ROOT);
            if (!STOP.contains(term)) {
                out.add(term);
            }
        }
        String han = text.replaceAll("[^\\p{IsHan}]", " ").strip();
        for (String run : han.split("\\s+")) {
            for (int i = 0; i + 2 <= run.length(); i += 2) {
                String bigram = run.substring(i, i + 2);
                if (!STOP.contains(bigram)) {
                    out.add(bigram);
                }
            }
        }
        return out;
    }

    /** The text of the cluster's latest message, or "" when its messages are gone. */
    private String latestText(EventCluster cluster) {
        List<String> messages = links.targets(cluster.id(), "message");
        for (int i = messages.size() - 1; i >= 0; i--) {
            var event = events.findEvent(messages.get(i));
            if (event.isPresent()) {
                InboxEvent e = event.get();
                return e.text() == null ? "" : e.text();
            }
        }
        return "";
    }

    /** The source of the cluster's latest message, or null when its messages are gone. */
    private String sourceOf(EventCluster cluster) {
        List<String> messages = links.targets(cluster.id(), "message");
        for (int i = messages.size() - 1; i >= 0; i--) {
            var event = events.findEvent(messages.get(i));
            if (event.isPresent()) {
                return event.get().source();
            }
        }
        return null;
    }
}
