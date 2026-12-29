package com.superagent.worker.hub;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.superagent.cluster.ClusterJobService;
import com.superagent.cluster.ClusterJobs;
import com.superagent.core.notify.NotificationDetector;
import com.superagent.core.notify.NotificationMessage;
import com.superagent.core.notify.NotificationPublisher;
import com.superagent.core.notify.NotificationSeverity;
import com.superagent.core.notify.NotificationStore;
import com.superagent.core.task.TaskStatus;
import com.superagent.core.task.TaskStore;
import com.superagent.core.tenant.Company;
import com.superagent.core.tenant.CompanyStore;
import com.superagent.core.tenant.TenantContext;
import com.superagent.core.worker.Worker;
import com.superagent.core.worker.WorkerStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

/**
 * Alerts the company that owns the Workers (or the operator for shared Workers) when its online Workers have no
 * capacity left, or when pending tasks are waiting beyond the queue threshold.
 */
@Component
public class WorkerCapacityDetector {

    private static final Logger log = LoggerFactory.getLogger(WorkerCapacityDetector.class);
    private static final ObjectMapper JSON = new ObjectMapper();

    private final NotificationStore store;
    private final NotificationPublisher publisher;
    private final WorkerStore workers;
    private final WorkerRegistry registry;
    private final TaskStore tasks;
    private final CompanyStore companies;
    private boolean notifyEnabled = true;

    public WorkerCapacityDetector(NotificationStore store, NotificationPublisher publisher, WorkerStore workers,
                                  WorkerRegistry registry, TaskStore tasks, CompanyStore companies) {
        this.store = store;
        this.publisher = publisher;
        this.workers = workers;
        this.registry = registry;
        this.tasks = tasks;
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
        ClusterJobs.run(cluster, "job:worker-capacity", Duration.ofMinutes(5), this::tickOnce);
    }

    private void tickOnce() {
        if (!notifyEnabled) {
            return;
        }
        for (Company company : companies.list()) {
            try {
                TenantContext.run(company.id(), this::evaluate);
            } catch (RuntimeException e) {
                log.warn("worker capacity detector for company {} failed: {}", company.id(), e.getMessage(), e);
            }
        }
    }

    void evaluate() {
        if (!enabled("worker_capacity")) {
            return;
        }
        int queueThreshold = threshold("worker_capacity", "count", 20);
        String companyId = TenantContext.require();
        boolean operator = Company.DEFAULT_ID.equals(companyId);
        List<Worker> online = workers.list().stream()
                .filter(w -> w.personal() ? companyId.equals(w.companyId()) : operator)
                .filter(w -> w.state() == Worker.State.ONLINE)
                .toList();
        String fingerprint = "capacity:worker";
        if (online.isEmpty()) {
            publisher.resolve(fingerprint, "没有在线的 Worker。");
            record("worker_capacity", "no online workers");
            return;
        }
        int capacity = 0;
        int running = 0;
        for (Worker worker : online) {
            capacity += Math.max(1, worker.capacity());
            running += registry.runs(worker.id());
        }
        int available = Math.max(0, capacity - running);
        long pending = tasks.listTasks().stream().filter(t -> t.status() == TaskStatus.PENDING).count();
        boolean full = available == 0 || (queueThreshold > 0 && pending > queueThreshold);
        if (full) {
            String title = available == 0
                    ? "Worker 容量已满：在线 " + online.size() + " 台没有空闲槽位"
                    : "等待任务 " + pending + " 个，超过阈值 " + queueThreshold;
            String body = "在线 Worker " + online.size() + " 台，总槽位 " + capacity + "，运行中 " + running
                    + "，空闲 " + available + "；等待中的任务 " + pending + " 个（排队阈值 " + queueThreshold
                    + "）。到「系统设置 → Workers」查看，必要时增加 Worker 或降低并发。";
            publisher.publish(NotificationMessage.alert("worker", NotificationSeverity.MINOR, title, body, fingerprint));
        } else {
            publisher.resolve(fingerprint, "Worker 有空闲容量（空闲 " + available + " 个槽位，等待任务 " + pending + " 个）。");
        }
        record("worker_capacity", online.size() + " online, " + available + " free, " + pending + " pending");
    }

    private boolean enabled(String key) {
        return store.detector(key).map(NotificationDetector::enabled).orElse(true);
    }

    private int threshold(String key, String field, int fallback) {
        String json = store.detector(key).map(NotificationDetector::thresholdJson).orElse(null);
        if (json == null || json.isBlank()) {
            return fallback;
        }
        try {
            JsonNode node = JSON.readTree(json);
            return node.has(field) ? node.get(field).asInt(fallback) : fallback;
        } catch (Exception e) {
            return fallback;
        }
    }

    private void record(String key, String value) {
        store.detector(key).ifPresent(d -> store.saveDetector(d.ran(Instant.now(), value)));
    }
}
