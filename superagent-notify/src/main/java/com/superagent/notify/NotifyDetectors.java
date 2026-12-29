package com.superagent.notify;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.superagent.core.channel.ChannelOutboxStore;
import com.superagent.core.gateway.GatewayReportMode;
import com.superagent.core.notify.NotificationDetector;
import com.superagent.core.notify.NotificationMessage;
import com.superagent.core.notify.NotificationPublisher;
import com.superagent.core.notify.NotificationSeverity;
import com.superagent.core.notify.NotificationStore;
import com.superagent.core.task.Task;
import com.superagent.core.task.TaskStatus;
import com.superagent.core.task.TaskStore;
import com.superagent.core.tenant.Company;
import com.superagent.core.tenant.CompanyStore;
import com.superagent.core.tenant.TenantContext;
import com.superagent.core.usage.UsageAggregateQuery;
import com.superagent.core.usage.UsageBucket;
import com.superagent.core.usage.UsageContext;
import com.superagent.core.usage.UsageGroup;
import com.superagent.core.usage.UsageRecord;
import com.superagent.core.usage.UsageStore;
import com.superagent.core.worker.Worker;
import com.superagent.core.worker.WorkerStore;
import com.superagent.platform.settings.SettingsService;
import com.superagent.platform.tenant.QuotaService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.FileStore;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * The periodic checks that turn facts into alerts: a personal Worker gone offline, and tasks piling up. Each runs
 * per company inside its tenant context, keeps its threshold in the detector row, and closes its alert when the
 * condition clears. Quota alerts arrive as events and are handled by {@link QuotaAlertListener}.
 */
@Component
public class NotifyDetectors {

    private static final Logger log = LoggerFactory.getLogger(NotifyDetectors.class);
    private static final ObjectMapper JSON = new ObjectMapper();

    private final NotificationStore store;
    private final NotificationPublisher publisher;
    private final WorkerStore workers;
    private final TaskStore tasks;
    private final CompanyStore companies;
    private final NotifyProperties props;
    private final UsageStore usage;
    private final ChannelOutboxStore outbox;
    private final SettingsService settings;
    private final QuotaService quota;
    private Path diskPath = Path.of("./data");
    private DiskProbe diskProbe = NotifyDetectors::filesystemDisk;

    public NotifyDetectors(NotificationStore store, NotificationPublisher publisher, WorkerStore workers,
                           TaskStore tasks, CompanyStore companies, NotifyProperties props, UsageStore usage,
                           ChannelOutboxStore outbox, SettingsService settings, QuotaService quota) {
        this.store = store;
        this.publisher = publisher;
        this.workers = workers;
        this.tasks = tasks;
        this.companies = companies;
        this.props = props;
        this.usage = usage;
        this.outbox = outbox;
        this.settings = settings;
        this.quota = quota;
    }


    private com.superagent.cluster.ClusterJobService cluster; // null in tests: runs on this node

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setCluster(com.superagent.cluster.ClusterJobService cluster) {
        this.cluster = cluster;
    }

    @org.springframework.beans.factory.annotation.Value("${superagent.notify.disk-path:./data}")
    void setDiskPath(String path) {
        if (path != null && !path.isBlank()) {
            this.diskPath = Path.of(path);
        }
    }

    void setDiskProbe(DiskProbe probe) {
        this.diskProbe = probe;
    }

    @Scheduled(fixedDelayString = "${superagent.notify.detector-ms:60000}")
    public void tick() {
        com.superagent.cluster.ClusterJobs.run(cluster, "job:notify-detectors",
                java.time.Duration.ofMinutes(5), this::tickOnce);
    }

    private void tickOnce() {
        if (!props.isEnabled()) {
            return;
        }
        for (Company company : companies.list()) {
            try {
                TenantContext.run(company.id(), this::run);
            } catch (RuntimeException e) {
                log.warn("notification detectors for company {} failed: {}", company.id(), e.getMessage(), e);
            }
        }
    }

    void run() {
        workersOffline();
        tasksBacklogged();
        tokenSurge();
        outboxBacklog();
        diskUsage();
        runAnomaly();
        quotaRunout();
    }

    /** A Worker that stopped connecting: what would run on it waits until it is back. */
    private void workersOffline() {
        if (!enabled("worker_offline")) {
            return;
        }
        String companyId = TenantContext.require();
        int minutes = threshold("worker_offline", "minutes", 5);
        Instant now = Instant.now();
        // A company's own computers alert that company; the platform's shared Workers alert the operator's company.
        boolean operator = com.superagent.core.tenant.Company.DEFAULT_ID.equals(companyId);
        List<Worker> mine = workers.list().stream()
                .filter(w -> w.personal() ? companyId.equals(w.companyId()) : operator)
                .filter(w -> w.state() != Worker.State.REVOKED).toList();
        int down = 0;
        for (Worker worker : mine) {
            if (worker.state() == Worker.State.LOST) {
                Instant seen = worker.lastSeenAt() == null ? worker.createdAt() : worker.lastSeenAt();
                if (seen != null && seen.isBefore(now.minus(Duration.ofMinutes(minutes)))) {
                    down++;
                    publisher.publish(NotificationMessage.alert("worker", NotificationSeverity.MAJOR,
                            "Worker「" + worker.name() + "」离线超过 " + minutes + " 分钟",
                            "它上面的任务排着队，恢复连接后会自动继续。到「系统设置 → Workers」查看。",
                            "worker:" + worker.id() + ":offline"));
                }
            } else if (worker.state() == Worker.State.ONLINE) {
                publisher.resolve("worker:" + worker.id() + ":offline", "Worker「" + worker.name() + "」已恢复连接。");
            }
        }
        record("worker_offline", down == 0 ? "没有离线的 Worker" : down + " 个 Worker 离线");
    }

    /** Tasks that have waited longer than the threshold: either the Workers are full or something is stuck. */
    private void tasksBacklogged() {
        if (!enabled("task_backlog")) {
            return;
        }
        int max = threshold("task_backlog", "count", 20);
        int minutes = threshold("task_backlog", "minutes", 10);
        Instant before = Instant.now().minus(Duration.ofMinutes(minutes));
        long waiting = tasks.listTasks().stream()
                .filter(t -> t.status() == TaskStatus.PENDING && t.createdAt() != null && t.createdAt().isBefore(before))
                .count();
        String fingerprint = "task_backlog:" + TenantContext.require();
        if (waiting >= max) {
            publisher.publish(NotificationMessage.alert("task", NotificationSeverity.MAJOR,
                    "有 " + waiting + " 个任务排队超过 " + minutes + " 分钟",
                    "可能 Worker 都在忙或有一台离线。到「任务」看排队情况，必要时增加 Worker 容量。",
                    fingerprint));
        } else {
            publisher.resolve(fingerprint, "任务排队已恢复正常（当前 " + waiting + " 个）。");
        }
        record("task_backlog", waiting + " 个任务排队超过 " + minutes + " 分钟");
    }

    /** Today's token use against the previous 7 days' daily average, once it is also over the absolute floor. */
    private void tokenSurge() {
        if (!enabled("token_surge")) {
            return;
        }
        double ratio = thresholdDouble("token_surge", "ratio", 2.0);
        long minTokens = thresholdLong("token_surge", "minTokens", 1_000_000L);
        if (ratio <= 0) {
            return;
        }
        ZoneId zone = settings.reportingZone(ZoneId.of("Asia/Shanghai").getId());
        Instant now = Instant.now();
        LocalDate today = LocalDate.ofInstant(now, zone);
        Instant from = today.minusDays(7).atStartOfDay(zone).toInstant();
        List<UsageBucket> rows = usage.aggregate(UsageAggregateQuery.of(from, now, GatewayReportMode.LEGACY,
                zone, UsageGroup.DAY));
        Map<LocalDate, Long> perDay = new HashMap<>();
        for (UsageBucket row : rows) {
            if (row.day() != null) {
                perDay.merge(LocalDate.parse(row.day()), row.total(), Long::sum);
            }
        }
        long todayTokens = perDay.getOrDefault(today, 0L);
        long baselineTotal = 0;
        for (int daysAgo = 1; daysAgo <= 7; daysAgo++) {
            baselineTotal += perDay.getOrDefault(today.minusDays(daysAgo), 0L);
        }
        double baseline = baselineTotal / 7.0;
        boolean surge = todayTokens > minTokens && (baseline <= 0 || todayTokens > ratio * baseline);
        String fingerprint = "usage:tokens";
        if (surge) {
            String times = baseline <= 0
                    ? "前 7 天无消耗"
                    : String.format(Locale.ROOT, "是前 7 天日均的 %.1f 倍", todayTokens / baseline);
            publisher.publish(NotificationMessage.alert("usage", NotificationSeverity.MINOR,
                    "今日 token 消耗 " + todayTokens + "，" + times,
                    String.format(Locale.ROOT, "今天已用 %d tokens，前 7 天日均 %d tokens（阈值：%.1f 倍且超过 %d）。"
                                    + "到「用量」页按人、项目、模型看看是谁用多了。",
                            todayTokens, Math.round(baseline), ratio, minTokens), fingerprint));
        } else {
            publisher.resolve(fingerprint, "今日 token 消耗已回到正常范围（" + todayTokens + "）。");
        }
        record("token_surge", todayTokens + " tokens today, 7d avg " + Math.round(baseline));
    }

    /** Channel sends waiting in the outbox: too many pending, or the oldest waiting past the limit. */
    private void outboxBacklog() {
        if (!enabled("outbox_backlog")) {
            return;
        }
        int maxPending = threshold("outbox_backlog", "count", 50);
        int maxMinutes = threshold("outbox_backlog", "minutes", 10);
        ChannelOutboxStore.Backlog backlog = outbox.backlog();
        int pending = backlog == null ? 0 : backlog.pending();
        Instant oldest = backlog == null ? null : backlog.oldestCreatedAt();
        Instant now = Instant.now();
        long oldestMinutes = oldest == null ? 0 : Math.max(0, Duration.between(oldest, now).toMinutes());
        boolean overCount = maxPending > 0 && pending >= maxPending;
        boolean stale = maxMinutes > 0 && oldest != null && oldest.isBefore(now.minus(Duration.ofMinutes(maxMinutes)));
        String fingerprint = "channel:outbox:backlog";
        if (overCount || stale) {
            publisher.publish(NotificationMessage.alert("channel", NotificationSeverity.MINOR,
                    "渠道出站队列积压：等待发送 " + pending + " 条",
                    (oldest == null ? "" : "最老的一条已等待 " + oldestMinutes + " 分钟。")
                            + "到「系统设置 → 告警与通知」的投递记录或「系统设置 → 办公软件」看渠道健康，"
                            + "必要时检查连接与发送限流。", fingerprint));
        } else {
            publisher.resolve(fingerprint, "渠道出站队列已恢复正常（等待 " + pending + " 条）。");
        }
        record("outbox_backlog", pending + " pending" + (oldest == null ? "" : ", oldest " + oldestMinutes + " min"));
    }

    /** The disk where the server's data lives: warning past {@code warn}%, critical past {@code critical}%. */
    private void diskUsage() {
        if (!enabled("disk_usage")) {
            return;
        }
        double warn = thresholdDouble("disk_usage", "warn", 85.0);
        double critical = thresholdDouble("disk_usage", "critical", 95.0);
        DiskSnapshot snapshot;
        try {
            snapshot = diskProbe.read(diskPath);
        } catch (Exception e) {
            log.warn("disk usage check for {} failed: {}", diskPath, e.getMessage());
            return;
        }
        double used = snapshot.usedPercent();
        String fingerprint = "capacity:disk";
        if (used > warn) {
            boolean urgent = used > critical;
            double gib = 1024.0 * 1024 * 1024;
            publisher.publish(NotificationMessage.alert("capacity",
                    urgent ? NotificationSeverity.CRITICAL : NotificationSeverity.MINOR,
                    String.format(Locale.ROOT, "数据目录磁盘使用率 %.1f%%", used),
                    String.format(Locale.ROOT, "%s 所在磁盘：可用 %.1f GB / 共 %.1f GB（阈值：告警 %.0f%%、严重 %.0f%%）。"
                                    + "清理旧日志、工作区、附件，或扩容。", diskPath, snapshot.usableBytes() / gib,
                            snapshot.totalBytes() / gib, warn, critical), fingerprint));
        } else {
            publisher.resolve(fingerprint, String.format(Locale.ROOT, "数据目录磁盘使用率已恢复正常（%.1f%%）。", used));
        }
        record("disk_usage", String.format(Locale.ROOT, "%.1f%% used", used));
    }

    /** One model run costing a tenth of the company's daily spend (or the configured floor) is worth noting. */
    private void runAnomaly() {
        if (!enabled("run_anomaly")) {
            return;
        }
        double ratio = thresholdDouble("run_anomaly", "ratio", 0.1);
        double minUsd = thresholdDouble("run_anomaly", "minUsd", 0.5);
        int windowMinutes = threshold("run_anomaly", "windowMinutes", 10);
        if (ratio <= 0 || windowMinutes <= 0) {
            return;
        }
        Instant now = Instant.now();
        ZoneId zone = settings.reportingZone(ZoneId.of("Asia/Shanghai").getId());
        Instant dayStart = LocalDate.ofInstant(now, zone).atStartOfDay(zone).toInstant();
        double dailySpend = spend(UsageAggregateQuery.of(dayStart, now, GatewayReportMode.LEGACY, zone,
                UsageGroup.DAY));
        if (dailySpend <= 0) {
            record("run_anomaly", "0 anomalous runs (no daily spend)");
            return;
        }
        double floor = Math.max(minUsd, ratio * dailySpend);
        List<UsageRecord> recent = usage.between(null, now.minus(Duration.ofMinutes(windowMinutes)), now);
        int anomalies = 0;
        for (UsageRecord record : recent) {
            if (record.localAccount() || UsageContext.SOURCE_GATEWAY.equals(record.source())
                    || record.costUsd() == null || record.costUsd() <= floor) {
                continue;
            }
            anomalies++;
            publisher.publish(NotificationMessage.notice("usage", NotificationSeverity.INFO,
                    String.format(Locale.ROOT, "单轮调用花费 $%.2f，超过公司日消耗的 %.0f%%",
                            record.costUsd(), ratio * 100),
                    String.format(Locale.ROOT, "模型 %s，用户 %s，来源 %s；今天公司已花 $%.2f，单轮阈值 $%.2f。"
                                    + "到「用量」页查看完整记录。",
                            record.model() == null ? "unknown" : record.model(),
                            record.user() == null ? "unknown" : record.user(),
                            record.source() == null ? "unknown" : record.source(), dailySpend, floor),
                    "usage:run:" + record.id()));
        }
        record("run_anomaly", anomalies + " anomalous runs (daily $"
                + String.format(Locale.ROOT, "%.2f", dailySpend) + ", threshold $"
                + String.format(Locale.ROOT, "%.2f", floor) + ")");
    }

    /** Company budget against the recent daily pace: warn when what is left cannot cover the next few days. */
    private void quotaRunout() {
        if (!enabled("quota_runout")) {
            return;
        }
        int days = threshold("quota_runout", "days", 3);
        if (days <= 0) {
            return;
        }
        double budget = quota.limits().monthlyBudgetUsd();
        if (budget <= 0) {
            publisher.resolve("usage:budget_runout", "公司没有设置月度预算。");
            record("quota_runout", "no monthly budget");
            return;
        }
        double spent = quota.spentThisMonthUsd();
        double remaining = Math.max(0, budget - spent);
        Instant now = Instant.now();
        ZoneId zone = settings.reportingZone(ZoneId.of("Asia/Shanghai").getId());
        double recentSpend = spend(UsageAggregateQuery.of(now.minus(Duration.ofDays(days)), now,
                GatewayReportMode.LEGACY, zone, UsageGroup.DAY));
        double average = recentSpend / days;
        String fingerprint = "usage:budget_runout";
        if (average > 0 && remaining < average * days) {
            publisher.publish(NotificationMessage.alert("usage", NotificationSeverity.MINOR,
                    String.format(Locale.ROOT, "公司月度预算预计不足 %d 天用量", days),
                    String.format(Locale.ROOT, "本月预算 $%.2f，已用 $%.2f，剩余 $%.2f；最近 %d 天日均约 $%.2f。"
                                    + "到「用量」页查看构成，必要时调整预算。",
                            budget, spent, remaining, days, average), fingerprint));
        } else {
            publisher.resolve(fingerprint, String.format(Locale.ROOT,
                    "公司月度预算还有余量（剩余 $%.2f，最近 %d 天日均 $%.2f）。", remaining, days, average));
        }
        record("quota_runout", String.format(Locale.ROOT, "remaining $%.2f, %dd avg $%.2f", remaining, days, average));
    }

    private double spend(UsageAggregateQuery query) {
        double total = 0;
        for (UsageBucket bucket : usage.aggregate(query)) {
            if (bucket.costUsd() != null) {
                total += bucket.costUsd();
            }
        }
        return total;
    }

    @FunctionalInterface
    interface DiskProbe {
        DiskSnapshot read(Path path) throws IOException;
    }

    record DiskSnapshot(double usedPercent, long usableBytes, long totalBytes) {
    }

    private static DiskSnapshot filesystemDisk(Path path) throws IOException {
        Path existing = path.toAbsolutePath().normalize();
        while (existing != null && !Files.exists(existing)) {
            existing = existing.getParent();
        }
        FileStore store = Files.getFileStore(existing == null ? Path.of(".").toAbsolutePath().normalize() : existing);
        long total = store.getTotalSpace();
        long usable = store.getUsableSpace();
        double used = total <= 0 ? 0 : (1.0 - (double) usable / total) * 100.0;
        return new DiskSnapshot(used, usable, total);
    }

    private boolean enabled(String key) {
        return store.detector(key).map(NotificationDetector::enabled).orElse(true);
    }

    private int threshold(String key, String field, int fallback) {
        JsonNode node = thresholdNode(key);
        return node != null && node.has(field) ? node.get(field).asInt(fallback) : fallback;
    }

    private long thresholdLong(String key, String field, long fallback) {
        JsonNode node = thresholdNode(key);
        return node != null && node.has(field) ? node.get(field).asLong(fallback) : fallback;
    }

    private double thresholdDouble(String key, String field, double fallback) {
        JsonNode node = thresholdNode(key);
        return node != null && node.has(field) ? node.get(field).asDouble(fallback) : fallback;
    }

    private JsonNode thresholdNode(String key) {
        String json = store.detector(key).map(NotificationDetector::thresholdJson).orElse(null);
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            return JSON.readTree(json);
        } catch (Exception e) {
            return null;
        }
    }

    private void record(String key, String value) {
        store.detector(key).ifPresent(d -> store.saveDetector(d.ran(Instant.now(), value)));
    }
}
