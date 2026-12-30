package com.superagent.event.channel;

import com.superagent.core.channel.ChannelHealth;
import com.superagent.core.channel.ChannelSettings;
import com.superagent.core.notify.NotificationMessage;
import com.superagent.core.notify.NotificationPublisher;
import com.superagent.core.notify.NotificationSeverity;
import com.superagent.core.settings.SystemSettingStore;
import com.superagent.core.tenant.TenantContext;
import com.superagent.platform.tenant.CompanyService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * A company's IM channel gone wrong: its connection reports an error, or sends keep failing with none getting
 * through. Raised through the notification module, cleared when the channel recovers.
 */
@Component
public class ChannelAlertDetector {

    private static final Logger log = LoggerFactory.getLogger(ChannelAlertDetector.class);
    /** Failed sends since the last look before a failure-rate alert can fire. */
    static final int FAILED_SENDS = ChannelSettings.MIN_FAILURES;

    private final ChannelHealthService health;
    private final CompanyService companies;
    private final ObjectProvider<NotificationPublisher> publisher;
    private final Map<String, long[]> seen = new ConcurrentHashMap<>(); // company/channel → {outbound, failures}
    private ChannelOutboxService outbox; // null in tests: no backlog check
    private SystemSettingStore settings; // null in tests: defaults

    private com.superagent.cluster.ClusterJobService cluster; // null in tests: runs on this node

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setCluster(com.superagent.cluster.ClusterJobService cluster) {
        this.cluster = cluster;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setOutbox(ChannelOutboxService outbox) {
        this.outbox = outbox;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setSettings(SystemSettingStore settings) {
        this.settings = settings;
    }

    public ChannelAlertDetector(ChannelHealthService health, CompanyService companies,
                                ObjectProvider<NotificationPublisher> publisher) {
        this.health = health;
        this.companies = companies;
        this.publisher = publisher;
    }

    @Scheduled(fixedDelayString = "${superagent.notify.channel-check-ms:300000}")
    public void tick() {
        com.superagent.cluster.ClusterJobs.run(cluster, "job:channel-alert", this::tickOnce);
    }

    private void tickOnce() {
        NotificationPublisher p = publisher.getIfAvailable();
        if (p == null) {
            return;
        }
        companies.forEach(() -> {
            try {
                check(p);
            } catch (RuntimeException e) {
                log.warn("channel alert check failed: {}", e.getMessage());
            }
        });
    }

    void check(NotificationPublisher p) {
        String company = TenantContext.require();
        Map<String, String> all = settings == null ? Map.of() : settings.all();
        for (ChannelHealth h : health.all()) {
            String channel = h.channel();
            ChannelSettings.Limits limits = ChannelSettings.limits(all, channel, ChannelSettings.DEFAULT_PER_MINUTE);
            String down = "channel:" + channel + ":down";
            if ("error".equals(h.status())) {
                p.publish(NotificationMessage.alert("channel", NotificationSeverity.MAJOR,
                        "渠道「" + channel + "」连接出错",
                        (h.lastError() == null ? "" : h.lastError() + "。") + "消息收不到也发不出，到「系统设置 → 办公软件」检查应用配置。",
                        down));
            } else if ("connected".equals(h.status()) || "webhook".equals(h.status())) {
                p.resolve(down, "渠道「" + channel + "」已恢复连接。");
            }

            long[] before = seen.put(company + "/" + channel, new long[] {h.outbound(), h.failures()});
            if (before != null) {
                String failing = "channel:" + channel + ":send";
                long sent = h.outbound() - before[0];
                long failed = h.failures() - before[1];
                long attempts = sent + failed;
                boolean failingRate = limits.failureRate() > 0 && failed >= FAILED_SENDS
                        && attempts > 0 && failed * 100 >= limits.failureRate() * attempts;
                if (failingRate) {
                    p.publish(NotificationMessage.alert("channel", NotificationSeverity.MAJOR,
                            "渠道「" + channel + "」出站失败率偏高",
                            "最近一次检查以来成功 " + sent + " 条、失败 " + failed + " 条（失败率 "
                                    + Math.round(failed * 100.0 / attempts) + "%），阈值 " + limits.failureRate()
                                    + "%。到「可观测」看 channel:" + channel + " 的投递记录。",
                            failing));
                } else if (attempts > 0) {
                    p.resolve(failing, "渠道「" + channel + "」出站恢复正常。");
                }
            }

            if (outbox != null && limits.backlog() > 0) {
                int pending = outbox.backlog(channel).pending();
                String backlogFailing = "channel:" + channel + ":backlog";
                if (pending >= limits.backlog()) {
                    p.publish(NotificationMessage.alert("channel", NotificationSeverity.MINOR,
                            "渠道「" + channel + "」出站积压",
                            "当前待发送 " + pending + " 条，阈值 " + limits.backlog()
                                    + " 条。到「系统设置 → 办公软件」查看发送限流与告警阈值。",
                            backlogFailing));
                } else {
                    p.resolve(backlogFailing, "渠道「" + channel + "」出站积压已恢复（待发送 " + pending + " 条）。");
                }
            }

            if (limits.latencyMs() > 0 && h.lastSendMs() > 0) {
                String latencyFailing = "channel:" + channel + ":latency";
                if (h.lastSendMs() >= limits.latencyMs()) {
                    p.publish(NotificationMessage.alert("channel", NotificationSeverity.MINOR,
                            "渠道「" + channel + "」出站延迟偏高",
                            "最近一次成功发送耗时 " + h.lastSendMs() + " ms，阈值 " + limits.latencyMs()
                                    + " ms。到「可观测」看 channel:" + channel + " 的投递记录。",
                            latencyFailing));
                } else {
                    p.resolve(latencyFailing,
                            "渠道「" + channel + "」出站延迟已恢复（" + h.lastSendMs() + " ms）。");
                }
            }
        }
    }
}
