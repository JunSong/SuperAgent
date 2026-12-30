package com.superagent.files;

import com.superagent.cluster.ClusterJobService;
import com.superagent.cluster.ClusterJobs;
import com.superagent.core.notify.NotificationDetector;
import com.superagent.core.notify.NotificationMessage;
import com.superagent.core.notify.NotificationPublisher;
import com.superagent.core.notify.NotificationSeverity;
import com.superagent.core.notify.NotificationStore;
import com.superagent.core.tenant.Company;
import com.superagent.core.tenant.CompanyStore;
import com.superagent.core.tenant.TenantContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;

/**
 * Periodically writes, reads back and removes a small file through each company's active file storage channel.
 * A failed probe raises a critical alert for the company's administrators and resolves when the store works again.
 */
@Component
public class FileStorageHealthDetector {

    private static final Logger log = LoggerFactory.getLogger(FileStorageHealthDetector.class);

    private final FileStorageService storage;
    private final NotificationStore store;
    private final NotificationPublisher publisher;
    private final CompanyStore companies;
    private boolean notifyEnabled = true;

    public FileStorageHealthDetector(FileStorageService storage, NotificationStore store,
                                     NotificationPublisher publisher, CompanyStore companies) {
        this.storage = storage;
        this.store = store;
        this.publisher = publisher;
        this.companies = companies;
    }

    @Value("${superagent.notify.enabled:true}")
    void setNotifyEnabled(boolean enabled) {
        this.notifyEnabled = enabled;
    }

    private ClusterJobService cluster; // null in tests: runs on this node

    @Autowired(required = false)
    void setCluster(ClusterJobService cluster) {
        this.cluster = cluster;
    }

    @Scheduled(fixedDelayString = "${superagent.files.health-check-ms:300000}")
    public void tick() {
        ClusterJobs.run(cluster, "job:file-storage-health", Duration.ofMinutes(10), this::tickOnce);
    }

    private void tickOnce() {
        if (!notifyEnabled) {
            return;
        }
        for (Company company : companies.list()) {
            try {
                TenantContext.run(company.id(), this::evaluate);
            } catch (RuntimeException e) {
                log.warn("file storage health check for company {} failed: {}", company.id(), e.getMessage(), e);
            }
        }
    }

    void evaluate() {
        if (!enabled("storage_health")) {
            return;
        }
        String fingerprint = "capacity:storage";
        String type = "unknown";
        try {
            type = storage.activeType();
            storage.verifyActive();
            publisher.resolve(fingerprint, "文件存储已恢复正常（" + type + "）。");
            record("storage_health", type + " ok");
        } catch (RuntimeException e) {
            String reason = e.getMessage() == null || e.getMessage().isBlank()
                    ? e.getClass().getSimpleName() : e.getMessage();
            publisher.publish(NotificationMessage.alert("capacity", NotificationSeverity.CRITICAL,
                    "文件存储不可用（" + type + "）",
                    "当前文件存储渠道的写入/读回探针失败：" + reason
                            + "。到「系统设置 → 文件存储」检查存储渠道配置；新文件可能无法保存。", fingerprint));
            record("storage_health", type + " failed: " + reason);
        }
    }

    private boolean enabled(String key) {
        return store.detector(key).map(NotificationDetector::enabled).orElse(true);
    }

    private void record(String key, String value) {
        store.detector(key).ifPresent(d -> store.saveDetector(d.ran(Instant.now(), value)));
    }
}
