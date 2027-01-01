package com.superagent.assets;

import com.superagent.core.tenant.Company;
import com.superagent.core.tenant.CompanyStore;
import com.superagent.core.tenant.TenantContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

import java.time.Duration;

/** Startup backfill and the hourly ledger check. A failed company does not stop the others. */
@Configuration(proxyBeanMethods = false)
@EnableScheduling
public class AssetConfiguration implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(AssetConfiguration.class);

    private final CompanyStore companies;
    private final AssetSyncService sync;
    private com.superagent.cluster.ClusterJobService cluster;

    public AssetConfiguration(CompanyStore companies, AssetSyncService sync) {
        this.companies = companies;
        this.sync = sync;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setCluster(com.superagent.cluster.ClusterJobService cluster) {
        this.cluster = cluster;
    }

    @Override
    public void run(ApplicationArguments args) {
        reconcileAll();
    }

    @Scheduled(fixedDelayString = "${superagent.assets.reconcile-ms:3600000}", initialDelay = 3_600_000)
    public void tick() {
        com.superagent.cluster.ClusterJobs.run(cluster, "job:asset-reconcile", Duration.ofMinutes(20), this::reconcileAll);
    }

    void reconcileAll() {
        for (Company c : companies.list()) {
            if (!c.enabled()) {
                continue;
            }
            try {
                TenantContext.run(c.id(), sync::reconcile);
            } catch (RuntimeException e) {
                log.warn("asset backfill skipped for {}: {}", c.id(), e.toString());
            }
        }
    }
}
