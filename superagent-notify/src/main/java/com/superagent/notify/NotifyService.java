package com.superagent.notify;

import com.superagent.api.notify.ChannelDto;
import com.superagent.api.notify.DeliveryDto;
import com.superagent.api.notify.DetectorDto;
import com.superagent.api.notify.NotificationDto;
import com.superagent.api.notify.NotifyRequests;
import com.superagent.api.notify.RouteDto;
import com.superagent.api.notify.SilenceDto;
import com.superagent.core.error.NotFoundException;
import com.superagent.core.notify.ChannelInstance;
import com.superagent.core.notify.ChannelType;
import com.superagent.core.notify.DeliveryState;
import com.superagent.core.notify.Notification;
import com.superagent.core.notify.NotificationDelivery;
import com.superagent.core.notify.NotificationDetector;
import com.superagent.core.notify.NotificationKind;
import com.superagent.core.notify.NotificationMessage;
import com.superagent.core.notify.NotificationPublisher;
import com.superagent.core.notify.NotificationRoute;
import com.superagent.core.notify.NotificationSeverity;
import com.superagent.core.notify.NotificationSilence;
import com.superagent.core.notify.NotificationStatus;
import com.superagent.core.notify.NotificationStore;
import com.superagent.core.org.Department;
import com.superagent.core.org.OrgStore;
import com.superagent.core.user.User;
import com.superagent.core.user.UserStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * The one place notifications are created and read. It records a notification, works out its recipients through
 * routes and silences, and leaves one delivery per channel to the worker. Modules above inject the core
 * {@link NotificationPublisher} this implements; modules below only know that interface.
 */
@Service
public class NotifyService implements NotificationPublisher {

    private static final Logger log = LoggerFactory.getLogger(NotifyService.class);
    private static final String INAPP_ID = "inapp";
    private static final int LIST_LIMIT = 300;

    private final NotificationStore store;
    private final Map<ChannelType, NotifyChannel> adapters;
    private final NotifySecrets secrets;
    private final UserStore users;
    private final com.superagent.core.org.OrgStore org;
    private final NotifyProperties props;

    public NotifyService(NotificationStore store, List<NotifyChannel> channels, NotifySecrets secrets,
                         UserStore users, com.superagent.core.org.OrgStore org, NotifyProperties props) {
        this.store = store;
        this.adapters = new EnumMap<>(ChannelType.class);
        channels.forEach(c -> adapters.put(c.type(), c));
        this.secrets = secrets;
        this.users = users;
        this.org = org;
        this.props = props;
    }

    // --- publishing ---

    /** Never fails the caller's work: an alert that cannot be recorded is logged, not thrown. */
    @Override
    public void publish(NotificationMessage message) {
        try {
            record(message);
        } catch (RuntimeException e) {
            log.warn("notification not recorded: {}", e.getMessage(), e);
        }
    }

    /** Records one notification (or bumps the open alert with the same fingerprint) and queues its deliveries. */
    public synchronized Notification record(NotificationMessage message) {
        if (message.kind() == NotificationKind.ALERT
                && (message.fingerprint() == null || message.fingerprint().isBlank())) {
            throw new IllegalArgumentException("an alert needs a fingerprint");
        }
        Instant now = Instant.now();
        Optional<Notification> open = message.fingerprint() == null || message.fingerprint().isBlank()
                ? Optional.empty() : store.findFiring(message.fingerprint());
        if (open.isPresent()) {
            Notification existing = open.get();
            Notification updated = new Notification(existing.id(), message.kind(), message.source(),
                    message.severity(), message.title(), message.body(), message.link(), message.labels(),
                    existing.fingerprint(), NotificationStatus.FIRING, message.recipient(), message.inapp(),
                    existing.count() + 1, existing.firstAt(), now, null);
            store.saveNotification(updated);
            if (message.kind() == NotificationKind.ALERT && repeatDue(message, existing, now)
                    && !acknowledged(updated)) {
                createDeliveries(updated, true);
            }
            return updated;
        }
        Notification n = new Notification(UUID.randomUUID().toString(), message.kind(), message.source(),
                message.severity(), message.title(), message.body(), message.link(), message.labels(),
                message.fingerprint(), NotificationStatus.FIRING, message.recipient(), message.inapp(), 1, now, now,
                null);
        store.saveNotification(n);
        createDeliveries(n, false);
        return n;
    }

    /** The condition is gone: the open alert closes and every channel is told once. */
    @Override
    public synchronized void resolve(String fingerprint, String body) {
        if (fingerprint == null || fingerprint.isBlank()) {
            return;
        }
        store.findFiring(fingerprint).ifPresent(existing -> {
            Instant now = Instant.now();
            Notification resolved = new Notification(existing.id(), existing.kind(), existing.source(),
                    existing.severity(), existing.title(), body == null ? existing.body() : body, existing.link(),
                    existing.labels(), existing.fingerprint(), NotificationStatus.RESOLVED, existing.recipient(),
                    existing.inapp(), existing.count(), existing.firstAt(), now, now);
            store.saveNotification(resolved);
            createDeliveries(resolved, true);
        });
    }

    /** Someone confirmed it, so a still-firing alert does not need to keep reminding every channel. */
    private boolean acknowledged(Notification n) {
        return store.deliveriesOf(n.id()).stream().anyMatch(d -> d.ackAt() != null);
    }

    /** A person confirms one delivery (the webhook page's "ack" / an IM read receipt). */
    public void ack(String deliveryId) {
        NotificationDelivery delivery = store.findDelivery(deliveryId)
                .orElseThrow(() -> new NotFoundException("No such notification delivery: " + deliveryId));
        if (delivery.ackAt() == null) {
            store.saveDelivery(delivery.acknowledged(Instant.now()));
        }
    }

    /**
     * Confirms by the delivery's own id, which the webhook payload carried out: the random id is the proof, so the
     * receiver needs no session. The whole notification is confirmed, so every channel stops repeating.
     */
    public java.util.Optional<String> ackByToken(String deliveryId) {
        return store.findDelivery(deliveryId).map(delivery -> {
            ack(delivery.id());
            ackNotification(delivery.notificationId());
            return delivery.notificationId();
        });
    }

    /** Confirms every delivery of one notification: one click on its record. */
    public NotificationDto ackNotification(String id) {
        Instant now = Instant.now();
        for (NotificationDelivery delivery : store.deliveriesOf(id)) {
            if (delivery.ackAt() == null) {
                store.saveDelivery(delivery.acknowledged(now));
            }
        }
        return get(id);
    }

    /** A still-firing alert may be repeated only after the longest repeat window of the routes that match it. */
    private boolean repeatDue(NotificationMessage message, Notification existing, Instant now) {
        int minutes = routesFor(message).stream().mapToInt(NotificationRoute::repeatMinutes).max().orElse(0);
        return minutes > 0 && !now.isBefore(existing.lastAt().plusSeconds(minutes * 60L));
    }

    // --- deliveries ---

    private void createDeliveries(Notification n, boolean reset) {
        Instant now = Instant.now();
        NotificationSilence silence = activeSilence(n);
        int groupMinutes = groupMinutesFor(n);
        for (ChannelInstance channel : channelsFor(n)) {
            if (!channel.sends(n.severity()) || excluded(n, channel)) {
                continue;
            }
            if (!adapters.containsKey(channel.type())) {
                continue; // a type this build does not send yet
            }
            for (String target : targets(n, channel)) {
                Optional<NotificationDelivery> found = store.findDelivery(n.id(), channel.id(), target);
                if (found.isPresent() && !reset) {
                    continue;
                }
                NotificationDelivery delivery = found.map(d -> d.retryNow(now))
                        .orElseGet(() -> new NotificationDelivery(UUID.randomUUID().toString(), n.id(), channel.id(),
                                target, DeliveryState.PENDING, 0, now, null, null, null, now));
                if (groupMinutes > 0 && channel.type() != ChannelType.INAPP) {
                    long windowMs = groupMinutes * 60_000L;
                    long start = now.toEpochMilli() / windowMs * windowMs;
                    delivery = delivery.grouped(channel.id() + ":" + target + ":" + start,
                            Instant.ofEpochMilli(start + windowMs));
                }
                if (silence != null) {
                    delivery = delivery.heldUntil(silence.endsAt(), "静默：" + (silence.reason() == null ? "" : silence.reason()));
                }
                store.saveDelivery(delivery);
            }
        }
    }

    private List<ChannelInstance> channelsFor(Notification n) {
        ensureInapp();
        List<ChannelInstance> all = store.channels();
        List<ChannelInstance> chosen;
        List<NotificationRoute> routes = routesFor(n);
        if (routes.isEmpty()) {
            // Alerts reach every enabled channel before anyone configures a route, so they work out of the box.
            // Notices are information: they stay in the product until an administrator adds a route that takes them
            // outside (the to-do page keeps its own item, so in-app delivery is added below only when asked for).
            chosen = n.kind() == NotificationKind.NOTICE
                    ? List.of()
                    : all.stream().filter(ChannelInstance::enabled)
                            .filter(c -> c.type() != ChannelType.INAPP || n.inapp()).toList();
        } else {
            Set<String> ids = new HashSet<>();
            routes.forEach(r -> ids.addAll(r.channelIds()));
            chosen = all.stream().filter(c -> ids.contains(c.id()))
                    .filter(c -> c.type() != ChannelType.INAPP || n.inapp()).toList();
        }
        if (n.inapp()) {
            List<ChannelInstance> withInapp = new ArrayList<>(chosen);
            all.stream().filter(c -> c.type() == ChannelType.INAPP && c.id().equals(INAPP_ID))
                    .filter(c -> withInapp.stream().noneMatch(x -> x.id().equals(c.id())))
                    .findFirst().ifPresent(withInapp::add);
            chosen = withInapp;
        }
        return chosen;
    }

    private List<NotificationRoute> routesFor(NotificationMessage message) {
        Notification probe = new Notification("", message.kind(), message.source(), message.severity(),
                message.title(), message.body(), message.link(), message.labels(), message.fingerprint(),
                NotificationStatus.FIRING, message.recipient(), message.inapp(), 1, Instant.now(), Instant.now(), null);
        return routesFor(probe);
    }

    private int groupMinutesFor(Notification n) {
        return routesFor(n).stream().mapToInt(NotificationRoute::groupMinutes).max().orElse(0);
    }

    private List<NotificationRoute> routesFor(Notification n) {
        return store.routes().stream().filter(r -> r.matches(n)).toList();
    }

    private List<String> targets(Notification n, ChannelInstance channel) {
        return switch (channel.type()) {
            case INAPP, SMS, EMAIL -> {
                List<String> people = recipientsFor(n);
                if (people.isEmpty() && channel.type() == ChannelType.EMAIL) {
                    yield List.of(""); // its own default recipients
                }
                yield people;
            }
            default -> List.of("");
        };
    }

    /**
     * Who the matched routes name, in order. A route may say {@code ADMIN}, {@code OWNER} (the notification's own
     * recipient), {@code USER:<id>} or {@code DEPT:<id>} (that department's manager). With none named, the
     * notification's recipient, or the company's administrators.
     */
    private List<String> recipientsFor(Notification n) {
        List<String> specs = routesFor(n).stream().flatMap(r -> r.recipients().stream()).toList();
        if (specs.isEmpty()) {
            return n.recipient() == null || n.recipient().isBlank() ? admins() : List.of(n.recipient());
        }
        Set<String> out = new LinkedHashSet<>();
        for (String spec : specs) {
            String s = spec == null ? "" : spec.strip();
            if (s.equalsIgnoreCase("ADMIN") || s.equalsIgnoreCase("ADMINS")) {
                out.addAll(admins());
            } else if (s.equalsIgnoreCase("OWNER") || s.equalsIgnoreCase("RECIPIENT")) {
                if (n.recipient() != null && !n.recipient().isBlank()) {
                    out.add(n.recipient());
                }
            } else if (s.regionMatches(true, 0, "USER:", 0, 5)) {
                String id = s.substring(5).strip();
                if (!id.isEmpty()) {
                    out.add(id);
                }
            } else if (s.regionMatches(true, 0, "DEPT:", 0, 5)) {
                String dept = s.substring(5).strip();
                if (!dept.isEmpty() && org != null) {
                    org.department(dept).map(Department::managerUserId)
                            .filter(m -> m != null && !m.isBlank()).ifPresent(out::add);
                }
            } else if (!s.isEmpty()) {
                out.add(s); // a plain user id
            }
        }
        return List.copyOf(out);
    }

    private NotificationSilence activeSilence(Notification n) {
        Instant now = Instant.now();
        return store.silences().stream().filter(s -> s.active(now) && s.matches(n)).findFirst().orElse(null);
    }

    private boolean excluded(Notification n, ChannelInstance channel) {
        return channel.id().equals(n.labels().get("exclude_channel"));
    }

    private List<String> admins() {
        return users.listUsers().stream().filter(u -> u.enabled() && u.isAdmin()).map(User::id).toList();
    }

    /** The to-do page is always a possible destination; make sure its virtual instance exists. */
    private void ensureInapp() {
        boolean present = store.channels().stream().anyMatch(c -> c.type() == ChannelType.INAPP);
        if (!present) {
            store.saveChannel(new ChannelInstance(INAPP_ID, ChannelType.INAPP, "站内通知", null, true, null,
                    NotificationSeverity.INFO, 0, null, null, Instant.now()));
        }
    }

    // --- the settings page ---

    public List<NotificationDto> list(NotificationKind kind, NotificationSeverity severity, String source,
                                      NotificationStatus status) {
        List<ChannelInstance> channels = store.channels();
        Map<String, String> names = new LinkedHashMap<>();
        channels.forEach(c -> names.put(c.id(), c.name()));
        return store.listNotifications(kind, severity, source, status, LIST_LIMIT).stream()
                .map(n -> toDto(n, names)).toList();
    }

    public NotificationDto get(String id) {
        Notification n = store.findNotification(id).orElseThrow(() -> new NotFoundException("No such notification: " + id));
        Map<String, String> names = new LinkedHashMap<>();
        store.channels().forEach(c -> names.put(c.id(), c.name()));
        return toDto(n, names);
    }

    public List<ChannelDto> channels() {
        ensureInapp();
        return store.channels().stream().map(NotifyService::toDto).toList();
    }

    public ChannelDto saveChannel(String id, NotifyRequests.Channel request) {
        if (request.type() == null || request.type().isBlank()) {
            throw new IllegalArgumentException("channel type is required");
        }
        ChannelType type;
        try {
            type = ChannelType.valueOf(request.type().strip().toUpperCase(Locale.ROOT));
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("unknown channel type: " + request.type());
        }
        if (type == ChannelType.INAPP && id == null) {
            throw new IllegalArgumentException("站内通知是内置渠道，不用新建");
        }
        ChannelInstance existing = id == null ? null
                : store.channel(id).orElseThrow(() -> new NotFoundException("No such notification channel: " + id));
        String channelId = existing == null ? UUID.randomUUID().toString() : existing.id();
        String config = request.config() != null ? secrets.encrypt(request.config())
                : existing == null ? null : existing.configCipher();
        ChannelInstance saved = new ChannelInstance(channelId, type,
                request.name() == null || request.name().isBlank() ? type.name() : request.name().strip(),
                request.target() == null ? null : request.target().strip(),
                request.enabled() == null || request.enabled(),
                config,
                NotificationSeverity.of(request.minSeverity()),
                existing == null ? 0 : existing.consecutiveFailures(),
                existing == null ? null : existing.lastSuccessAt(),
                existing == null ? null : existing.lastError(),
                existing == null ? Instant.now() : existing.createdAt());
        store.saveChannel(saved);
        return toDto(saved);
    }

    public void deleteChannel(String id) {
        if (INAPP_ID.equals(id)) {
            throw new IllegalArgumentException("站内通知不能删除");
        }
        store.deleteChannel(id);
    }

    /** Sends one test message through the channel; returns an error, or null when it went through. */
    public String testChannel(String id) {
        ChannelInstance channel = store.channel(id).orElseThrow(() -> new NotFoundException("No such notification channel: " + id));
        NotifyChannel adapter = adapters.get(channel.type());
        if (adapter == null) {
            return "这个渠道类型还不能发送";
        }
        Notification probe = new Notification(UUID.randomUUID().toString(), NotificationKind.NOTICE, "notify",
                NotificationSeverity.INFO, "测试通知", "这是一条测试通知，收到就说明渠道配好了。", null, Map.of(), null,
                NotificationStatus.FIRING, null, false, 1, Instant.now(), Instant.now(), null);
        String target = "";
        if (channel.type() == ChannelType.INAPP || channel.type() == ChannelType.SMS
                || channel.type() == ChannelType.EMAIL) {
            target = admins().stream().findFirst().orElse(null);
            if (target == null) {
                return "没有可以接收的管理员账号";
            }
        }
        try {
            adapter.send(channel, probe, secrets.decrypt(channel.configCipher()), target);
            return null;
        } catch (Exception e) {
            return e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
        }
    }

    public List<RouteDto> routes() {
        return store.routes().stream().map(NotifyService::toDto).toList();
    }

    public RouteDto saveRoute(String id, NotifyRequests.Route request) {
        NotificationRoute existing = id == null ? null
                : store.route(id).orElseThrow(() -> new NotFoundException("No such notification route: " + id));
        NotificationKind kind = null;
        if (request.kind() != null && !request.kind().isBlank()) {
            kind = NotificationKind.valueOf(request.kind().strip().toUpperCase(Locale.ROOT));
        }
        NotificationRoute saved = new NotificationRoute(existing == null ? UUID.randomUUID().toString() : existing.id(),
                request.name() == null || request.name().isBlank() ? "通知路由" : request.name().strip(),
                kind, request.source() == null || request.source().isBlank() ? null : request.source().strip(),
                NotificationSeverity.of(request.minSeverity()), request.labels(),
                request.enabled() == null || request.enabled(), request.channelIds(),
                request.repeatMinutes() == null ? 0 : Math.max(0, request.repeatMinutes()),
                request.groupMinutes() == null ? 0 : Math.max(0, request.groupMinutes()),
                request.recipients(),
                existing == null ? Instant.now() : existing.createdAt());
        store.saveRoute(saved);
        return toDto(saved);
    }

    public void deleteRoute(String id) {
        store.deleteRoute(id);
    }

    public List<SilenceDto> silences() {
        return store.silences().stream().map(NotifyService::toDto).toList();
    }

    public SilenceDto addSilence(NotifyRequests.Silence request, String by) {
        Instant now = Instant.now();
        int minutes = request.minutes() == null || request.minutes() <= 0 ? 60 : request.minutes();
        NotificationSilence silence = new NotificationSilence(UUID.randomUUID().toString(),
                request.source() == null || request.source().isBlank() ? null : request.source().strip(),
                request.labels(), now, now.plusSeconds(minutes * 60L), request.reason(), by, now);
        store.saveSilence(silence);
        return toDto(silence);
    }

    public void deleteSilence(String id) {
        store.deleteSilence(id);
    }

    public List<DetectorDto> detectors() {
        seedDetector("worker_offline", true, "{\"minutes\":5}", 60);
        seedDetector("task_backlog", true, "{\"count\":20,\"minutes\":10}", 60);
        seedDetector("token_surge", true, "{\"ratio\":2.0,\"minTokens\":1000000}", 60);
        seedDetector("outbox_backlog", true, "{\"count\":50,\"minutes\":10}", 60);
        seedDetector("worker_capacity", true, "{\"count\":20}", 60);
        seedDetector("disk_usage", true, "{\"warn\":85,\"critical\":95}", 60);
        seedDetector("run_anomaly", true, "{\"ratio\":0.1,\"minUsd\":0.5,\"windowMinutes\":10}", 60);
        seedDetector("quota_runout", true, "{\"days\":3}", 60);
        seedDetector("storage_health", true, "{}", 300);
        seedDetector("cli_health", true, "{}", 60);
        // Security rules (docs/superagent-agent-security.html §6.1): thresholds are read by SecurityDetectors.
        seedDetector("security_egress", true, "{}", 60);
        seedDetector("security_isolation", true, "{}", 60);
        seedDetector("security_permission", true, "{\"denyCount\":3}", 60);
        seedDetector("security_spend", true, "{}", 60);
        seedDetector("security_shared_write", true, "{}", 60);
        seedDetector("security_write_spike", true, "{\"factor\":5}", 60);
        seedDetector("security_first_write", true, "{}", 60);
        seedDetector("security_off_hours", true, "{\"writes\":10,\"start\":22,\"end\":7}", 60);
        return store.detectors().stream().map(NotifyService::toDto).toList();
    }

    public DetectorDto saveDetector(String key, NotifyRequests.Detector request) {
        NotificationDetector existing = store.detector(key).orElse(new NotificationDetector(key, true, "{}", 60, null, null));
        NotificationDetector saved = new NotificationDetector(key,
                request.enabled() == null || request.enabled(),
                request.thresholdJson() == null || request.thresholdJson().isBlank() ? existing.thresholdJson()
                        : request.thresholdJson(),
                request.intervalSeconds() == null ? existing.intervalSeconds() : Math.max(5, request.intervalSeconds()),
                existing.lastRunAt(), existing.lastValue());
        store.saveDetector(saved);
        return toDto(saved);
    }

    private void seedDetector(String key, boolean enabled, String threshold, int interval) {
        if (store.detector(key).isEmpty()) {
            store.saveDetector(new NotificationDetector(key, enabled, threshold, interval, null, null));
        }
    }

    /** Used by the dispatcher after a send: retries and channel health. */
    public NotificationStore store() {
        return store;
    }

    public NotifySecrets secrets() {
        return secrets;
    }

    public Map<ChannelType, NotifyChannel> adapters() {
        return adapters;
    }

    public NotifyProperties properties() {
        return props;
    }

    // --- retry ---

    public void retry(String deliveryId) {
        NotificationDelivery delivery = store.findDelivery(deliveryId)
                .orElseThrow(() -> new NotFoundException("No such notification delivery: " + deliveryId));
        store.saveDelivery(delivery.retryNow(Instant.now()));
    }

    // --- mapping ---

    private NotificationDto toDto(Notification n, Map<String, String> channelNames) {
        List<DeliveryDto> deliveries = store.deliveriesOf(n.id()).stream().map(d -> new DeliveryDto(d.id(),
                d.channelId(), channelNames.getOrDefault(d.channelId(), d.channelId()), d.target(),
                d.state().name().toLowerCase(Locale.ROOT), d.attempts(), d.nextAt(), d.error(), d.sentAt(), d.ackAt(),
                d.createdAt())).toList();
        Instant ackAt = deliveries.stream().map(DeliveryDto::ackAt).filter(java.util.Objects::nonNull)
                .max(Instant::compareTo).orElse(null);
        return new NotificationDto(n.id(), n.kind().name().toLowerCase(Locale.ROOT), n.source(),
                n.severity().name().toLowerCase(Locale.ROOT), n.title(), n.body(), n.link(), n.labels(),
                n.fingerprint(), n.status().name().toLowerCase(Locale.ROOT), n.recipient(), n.inapp(), n.count(),
                n.firstAt(), n.lastAt(), n.resolvedAt(), ackAt, ackAt != null, deliveries);
    }

    private static ChannelDto toDto(ChannelInstance c) {
        return new ChannelDto(c.id(), c.type().name().toLowerCase(Locale.ROOT), c.name(), c.target(), c.enabled(),
                c.minSeverity().name().toLowerCase(Locale.ROOT), c.configCipher() != null && !c.configCipher().isBlank(),
                c.consecutiveFailures(), c.lastSuccessAt(), c.lastError(), c.createdAt());
    }

    private static RouteDto toDto(NotificationRoute r) {
        return new RouteDto(r.id(), r.name(), r.kind() == null ? null : r.kind().name().toLowerCase(Locale.ROOT),
                r.source(), r.minSeverity().name().toLowerCase(Locale.ROOT), r.labels(), r.enabled(),
                r.channelIds(), r.repeatMinutes(), r.groupMinutes(), r.recipients(), r.createdAt());
    }

    private static SilenceDto toDto(NotificationSilence s) {
        return new SilenceDto(s.id(), s.source(), s.labels(), s.startsAt(), s.endsAt(), s.reason(), s.createdBy(),
                s.createdAt());
    }

    private static DetectorDto toDto(NotificationDetector d) {
        return new DetectorDto(d.key(), d.enabled(), d.thresholdJson(), d.intervalSeconds(), d.lastRunAt(),
                d.lastValue());
    }
}
