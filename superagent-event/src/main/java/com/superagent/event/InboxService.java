package com.superagent.event;

import com.superagent.core.inbox.EventPriority;
import com.superagent.core.inbox.EventSource;
import com.superagent.core.inbox.EventSourceStore;
import com.superagent.core.inbox.InboxEvent;
import com.superagent.core.inbox.InboxEventStore;
import com.superagent.core.inbox.InboxNotifyRequested;
import com.superagent.core.inbox.InboxProcessor;
import com.superagent.core.org.OrgStore;
import com.superagent.core.tenant.TenantContext;
import com.superagent.core.user.User;
import com.superagent.core.user.UserStore;
import com.superagent.platform.tenant.CompanyService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;

/**
 * The inbox — the owner's data intake: every message any source receives is triaged and stored at once
 * ({@link #ingest}), then handed to SuperAgent in batches by priority — urgent (P0) right away, important
 * (P1) hourly, routine (P2) in the daily digest. Receiving never waits on processing, so a slow model run
 * can't make a source drop messages.
 *
 * <p>Processing state lives in the DB (an event's {@code processed} flag, a source's last hourly /
 * digest run), so a restart neither loses nor repeats a window. Each owner's windows run one at a time.
 */
@Service
public class InboxService implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(InboxService.class);
    static final int BATCH_LIMIT = 300;
    private static final Duration RETRY_AFTER_FAILURE = Duration.ofMinutes(10);

    private final InboxEventStore events;
    private final EventSourceStore sources;
    private final InboxProcessor processor;
    private final OrgStore org;
    private final UserStore users;
    private final int retentionDays;
    private final Map<String, Object> ownerLocks = new ConcurrentHashMap<>();
    private final Map<String, Instant> failedUntil = new ConcurrentHashMap<>();
    /** Per source type: pushes a short line to the owner (e.g. a Feishu DM). Registered by connectors. */
    private final Map<String, BiConsumer<EventSource, String>> notifiers = new ConcurrentHashMap<>();
    private final ExecutorService urgent = Executors.newFixedThreadPool(2, daemon("inbox-urgent"));
    private final ScheduledExecutorService ticker = Executors.newSingleThreadScheduledExecutor(daemon("inbox-tick"));
    /** Per company: the day its old messages were last cleared. */
    private final Map<String, LocalDate> lastCleanup = new ConcurrentHashMap<>();
    private volatile boolean running;

    private final CompanyService companies;
    /** The company's rules (quiet window, digest time); null in tests, where the defaults apply. */
    private com.superagent.core.settings.SystemSettingStore settings;
    /** What went out through which channel; null in tests. */
    private com.superagent.core.notify.NotificationLogStore notificationLog;
    /** Wall clock; a test sets it so ingested and ticked times line up. */
    private java.util.function.Supplier<Instant> clock = Instant::now;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setSettings(com.superagent.core.settings.SystemSettingStore settings) {
        this.settings = settings;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setNotificationLog(com.superagent.core.notify.NotificationLogStore notificationLog) {
        this.notificationLog = notificationLog;
    }

    void useClock(java.util.function.Supplier<Instant> clock) {
        this.clock = clock;
    }

    public InboxService(CompanyService companies, InboxEventStore events, EventSourceStore sources, InboxProcessor processor, OrgStore org,
                        UserStore users, @Value("${superagent.inbox.retention-days:30}") int retentionDays) {
        this.companies = companies;
        this.events = events;
        this.sources = sources;
        this.processor = processor;
        this.org = org;
        this.users = users;
        this.retentionDays = Math.max(1, retentionDays);
    }

    public void registerNotifier(String sourceType, BiConsumer<EventSource, String> notifier) {
        notifiers.put(sourceType, notifier);
    }

    /**
     * Triage and store one received message (priority/reason are filled in here). A redelivered
     * message is dropped. An urgent one is processed immediately on a background thread.
     */
    public InboxEvent ingest(EventSource source, InboxEvent e, boolean fromOwner, boolean fromBot) {
        TriageRules.Decision d = TriageRules.triage(e, fromOwner, fromBot, people(source.owner()));
        boolean ignored = d.priority() == EventPriority.IGNORE;
        Instant now = clock.get();
        InboxEvent triaged = new InboxEvent(e.id(), source.owner(), e.source(), e.externalId(), e.chatId(), e.chatName(),
                e.chatType(), e.threadId(), e.senderId(), e.senderName(), e.text(), e.mentionsMe(), e.raw(),
                d.priority(), d.reason(), ignored, ignored ? "ignored" : null, e.occurredAt(), now, now);
        if (!events.insertIfAbsent(triaged)) {
            return null;
        }
        log.info("inbox {}: {} from {} in {} → {} ({})", source.owner(), triaged.source(), triaged.senderName(),
                triaged.chatName(), d.priority(), d.reason());
        if (d.priority() == EventPriority.P0 && running) {
            urgent.execute(TenantContext.wrap(() -> runWindow(source.owner(), source.type(), EventPriority.P0)));
        }
        return triaged;
    }

    /**
     * Who matters to the owner, by the names a source shows (display name and login name): their manager
     * and their direct reports. Names are matched as shown, so a namesake at the source counts too.
     */
    Map<String, String> people(String owner) {
        Map<String, String> out = new HashMap<>();
        org.managers().forEach((user, manager) -> {
            if (owner.equals(user)) {
                names(manager).forEach(n -> out.put(n, "上级"));
            } else if (owner.equals(manager)) {
                names(user).forEach(n -> out.putIfAbsent(n, "下属"));
            }
        });
        return out;
    }

    /** What a message might call this person: their username and display name. */
    private List<String> names(String userId) {
        User u = users.findById(userId).orElse(null);
        return Stream.of(u == null ? null : u.username(), u == null ? null : u.displayName()).filter(n -> n != null && !n.isBlank())
                .map(n -> n.strip().toLowerCase(Locale.ROOT)).distinct().toList();
    }

    /** SuperAgent wants the owner told now: push it through every enabled source that can message them. */
    @EventListener
    public void onNotify(InboxNotifyRequested request) {
        notifiers.forEach((type, notifier) -> sources.find(request.owner(), type).filter(EventSource::enabled)
                .ifPresent(source -> {
                    // One row per channel, kept whatever happens: it says what went out, and where it failed.
                    com.superagent.core.notify.NotificationLog entry =
                            com.superagent.core.notify.NotificationLog.pending(request.owner(), type, request.text());
                    recordNotification(entry);
                    try {
                        notifier.accept(source, request.text());
                        recordNotification(entry.sent());
                    } catch (RuntimeException e) {
                        recordNotification(entry.failed(e.getMessage()));
                        log.warn("inbox {}: could not push notification via {}: {}", request.owner(), type, e.getMessage());
                    }
                }));
    }

    private void recordNotification(com.superagent.core.notify.NotificationLog entry) {
        if (notificationLog == null) {
            return;
        }
        try {
            notificationLog.save(entry);
        } catch (RuntimeException e) {
            log.warn("inbox {}: could not keep the notification record: {}", entry.owner(), e.getMessage());
        }
    }

    /** One scheduler pass over every enabled source; also retries urgent messages a failed run left behind. */
    void tick(Instant now) {
        for (String type : notifiersOrDefault()) {
            for (EventSource s : sources.listEnabled(type)) {
                try {
                    runWindow(s.owner(), type, EventPriority.P0, now);
                    // P1 is handed over once its conversations have gone quiet (see runWindow): a sentence still
                    // being typed is not context yet.
                    runWindow(s.owner(), type, EventPriority.P1, now);
                    update(s.owner(), type, cur -> cur.withRuns(cur.lastDigestDate(), now));
                    ZoneId zone = zone(s.timezone());
                    ZonedDateTime local = now.atZone(zone);
                    if (!local.toLocalTime().isBefore(digestAt(s.digestTime()))
                            && !local.toLocalDate().equals(s.lastDigestDate())) {
                        runWindow(s.owner(), type, EventPriority.P2, now);
                        update(s.owner(), type, cur -> cur.withRuns(local.toLocalDate(), cur.lastHourlyAt()));
                    }
                } catch (RuntimeException ex) {
                    log.warn("inbox tick failed for {}: {}", s.owner(), ex.getMessage());
                }
            }
        }
        LocalDate today = LocalDate.now(ZoneId.systemDefault());
        if (!today.equals(lastCleanup.put(TenantContext.require(), today))) {
            int n = events.deleteBefore(now.minus(Duration.ofDays(retentionDays)));
            if (n > 0) {
                log.info("inbox: removed {} messages older than {} days", n, retentionDays);
            }
        }
    }

    /**
     * Processes one owner's pending messages of one priority as a batch. Failures leave the messages
     * pending; the window is then skipped for a while so a broken model setup doesn't retry every minute.
     */
    void runWindow(String owner, String type, EventPriority window) {
        runWindow(owner, type, window, clock.get());
    }

    /**
     * Processes one owner's pending messages of one priority as a batch. P1 waits until each conversation has been
     * quiet for the company's window (default 30 minutes), so a discussion still going on is handled in one piece.
     * Failures leave the messages pending; the window is then skipped for a while so a broken model setup doesn't
     * retry every minute.
     */
    void runWindow(String owner, String type, EventPriority window, Instant now) {
        String key = owner + "/" + type + "/" + window;
        Instant blocked = failedUntil.get(key);
        if (blocked != null && Instant.now().isBefore(blocked)) {
            return;
        }
        synchronized (ownerLocks.computeIfAbsent(owner, k -> new Object())) {
            EventSource source = sources.find(owner, type).orElse(null);
            if (source == null || !source.enabled()) {
                return;
            }
            List<InboxEvent> batch = events.pending(owner, window, BATCH_LIMIT);
            if (window == EventPriority.P1) {
                batch = quietEnough(batch, now);
            }
            if (batch.isEmpty()) {
                return;
            }
            InboxProcessor.Result result;
            try {
                result = processor.process(source, window, batch);
                failedUntil.remove(key);
            } catch (RuntimeException e) {
                failedUntil.put(key, Instant.now().plus(RETRY_AFTER_FAILURE));
                log.warn("inbox {} {} window failed ({} messages kept for retry): {}", owner, window, batch.size(),
                        e.getMessage());
                return;
            }
            batch.forEach(e -> events.update(e.processedNow()));
            log.info("inbox {} {} window: processed {} messages", owner, window, batch.size());
            BiConsumer<EventSource, String> notifier = notifiers.get(type);
            if (result != null && result.notifyText() != null && notifier != null) {
                try {
                    notifier.accept(source, result.notifyText());
                } catch (RuntimeException e) {
                    log.warn("inbox {}: could not push notification: {}", owner, e.getMessage());
                }
            }
        }
    }

    private Iterable<String> notifiersOrDefault() {
        return notifiers.isEmpty() ? List.of(EventSource.FEISHU) : notifiers.keySet();
    }

    private void update(String owner, String type, UnaryOperator<EventSource> change) {
        sources.find(owner, type).ifPresent(cur -> sources.save(change.apply(cur)));
    }

    /**
     * The P1 messages that may be handed over now: only those whose conversation has not received anything for the
     * company's quiet window (default 30 minutes). A chat with a newer message keeps its older ones waiting, so the
     * batch carries the whole discussion instead of its first half.
     */
    private List<InboxEvent> quietEnough(List<InboxEvent> batch, Instant now) {
        Instant cutoff = now.minus(Duration.ofMinutes(quietMinutes()));
        Map<String, Instant> latest = new HashMap<>();
        for (InboxEvent e : batch) {
            latest.merge(chatOf(e), e.receivedAt(), (a, b) -> a.isAfter(b) ? a : b);
        }
        return batch.stream().filter(e -> !latest.get(chatOf(e)).isAfter(cutoff)).toList();
    }

    private static String chatOf(InboxEvent e) {
        return e.source() + "/" + (e.chatId() == null ? "" : e.chatId());
    }

    private int quietMinutes() {
        return settings == null ? com.superagent.core.inbox.InboxSettings.DEFAULT_QUIET_MINUTES
                : com.superagent.core.inbox.InboxSettings.quietMinutes(settings.all());
    }

    /** The company's digest time when an administrator set one; otherwise the source's own. */
    private java.time.LocalTime digestAt(String perSource) {
        Map<String, String> all = settings == null ? Map.of() : settings.all();
        String saved = all.get(com.superagent.core.inbox.InboxSettings.DIGEST_TIME);
        return saved == null || saved.isBlank() ? digestTime(perSource)
                : com.superagent.core.inbox.InboxSettings.digestTime(all);
    }

    static ZoneId zone(String tz) {
        try {
            return tz == null || tz.isBlank() ? ZoneId.of("Asia/Shanghai") : ZoneId.of(tz);
        } catch (RuntimeException e) {
            return ZoneId.of("Asia/Shanghai");
        }
    }

    static LocalTime digestTime(String hhmm) {
        try {
            return hhmm == null || hhmm.isBlank() ? LocalTime.of(9, 0) : LocalTime.parse(hhmm);
        } catch (RuntimeException e) {
            return LocalTime.of(9, 0);
        }
    }

    // --- lifecycle ---

    @Override
    public void start() {
        running = true;
        ticker.scheduleWithFixedDelay(() -> companies.forEach(() -> {
            try {
                tick(Instant.now());
            } catch (RuntimeException e) {
                log.warn("inbox tick failed: {}", e.getMessage());
            }
        }), 30, 60, TimeUnit.SECONDS);
    }

    @Override
    public void stop() {
        running = false;
        ticker.shutdownNow();
        urgent.shutdownNow();
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    private static ThreadFactory daemon(String name) {
        return r -> {
            Thread t = new Thread(r, name);
            t.setDaemon(true);
            return t;
        };
    }
}
