package com.superagent.platform.provider;

import com.superagent.api.provider.ProviderDto;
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
 * Alerts when a CLI the company has configured credentials or a login for is not installed where its runs execute.
 * Unconfigured CLIs are ignored, so a server with one CLI is not warned about every optional one.
 */
@Component
public class CliHealthDetector {

    private static final Logger log = LoggerFactory.getLogger(CliHealthDetector.class);

    private final ProviderService providers;
    private final NotificationStore store;
    private final NotificationPublisher publisher;
    private final CompanyStore companies;
    private boolean notifyEnabled = true;

    public CliHealthDetector(ProviderService providers, NotificationStore store, NotificationPublisher publisher,
                             CompanyStore companies) {
        this.providers = providers;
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

    @Scheduled(fixedDelayString = "${superagent.notify.detector-ms:60000}")
    public void tick() {
        ClusterJobs.run(cluster, "job:cli-health", Duration.ofMinutes(5), this::tickOnce);
    }

    private void tickOnce() {
        if (!notifyEnabled) {
            return;
        }
        for (Company company : companies.list()) {
            try {
                TenantContext.run(company.id(), this::evaluate);
            } catch (RuntimeException e) {
                log.warn("CLI health detector for company {} failed: {}", company.id(), e.getMessage(), e);
            }
        }
    }

    void evaluate() {
        if (!enabled("cli_health")) {
            return;
        }
        int missing = 0;
        for (ProviderDto provider : providers.list()) {
            String fingerprint = "capacity:cli:" + provider.key();
            boolean shouldBeAvailable = provider.enabled() && provider.supported() && provider.installable()
                    && providers.canAuthenticate(provider.key());
            if (shouldBeAvailable && !provider.installed()) {
                missing++;
                publisher.publish(NotificationMessage.alert("capacity", NotificationSeverity.MINOR,
                        "CLI「" + provider.name() + "」不可用（未安装）",
                        "这个 CLI 已配置凭据或登录方式，但当前执行机器上没有找到 " + provider.cli()
                                + "。到「模型」页安装或升级，或检查对应 Worker 是否在线；需要它的任务和对话暂时无法运行。",
                        fingerprint));
            } else {
                publisher.resolve(fingerprint, "CLI「" + provider.name() + "」已可用。");
            }
        }
        record("cli_health", missing == 0 ? "all configured CLIs available"
                : missing + " configured CLI(s) unavailable");
    }

    private boolean enabled(String key) {
        return store.detector(key).map(NotificationDetector::enabled).orElse(true);
    }

    private void record(String key, String value) {
        store.detector(key).ifPresent(d -> store.saveDetector(d.ran(Instant.now(), value)));
    }
}
