package com.superagent.platform.notice;

import com.superagent.core.notice.NoticeEvents;
import com.superagent.core.task.AssigneeType;
import com.superagent.core.task.HumanTaskState;
import com.superagent.core.task.MergeState;
import com.superagent.core.task.Task;
import com.superagent.core.task.TaskStore;
import com.superagent.platform.tenant.CompanyService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.util.Locale;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * What the to-do page hears about work handed to people: a task assigned to someone, refused, blocked or finished, and
 * a delivery waiting for its merge. A task publishes the events of its own status; its human side is only in the row,
 * so this looks at the rows (the way the task watchdog does) and publishes what they say every tick. That is safe to
 * repeat: an item whose task hasn't moved is left as it is, so the page hears the same thing once, and a task still
 * waiting on its person doesn't reopen an item the user already settled.
 */
@Service
public class HumanTaskNoticeFeed implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(HumanTaskNoticeFeed.class);

    /** How far back a human task is worth looking at; older ones keep the items they already have. */
    private static final Duration FRESH = Duration.ofDays(14);

    private final CompanyService companies;
    private final TaskStore tasks;
    private final ApplicationEventPublisher events;
    private final long intervalSeconds;
    private final Duration acceptTimeout;
    private final Duration mergeWaitTimeout;
    private final ScheduledExecutorService ticker = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "human-task-notices");
        t.setDaemon(true);
        return t;
    });
    private volatile boolean running;

    private com.superagent.cluster.ClusterJobService cluster; // null in tests: runs on this node

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setCluster(com.superagent.cluster.ClusterJobService cluster) {
        this.cluster = cluster;
    }

    public HumanTaskNoticeFeed(CompanyService companies, TaskStore tasks, ApplicationEventPublisher events,
                               @Value("${superagent.notice.human-task-interval-seconds:30}") long intervalSeconds,
                               @Value("${superagent.notice.human-task-accept-timeout-minutes:1440}") long acceptTimeoutMinutes,
                               @Value("${superagent.notice.merge-wait-timeout-minutes:1440}") long mergeWaitTimeoutMinutes) {
        this.companies = companies;
        this.tasks = tasks;
        this.events = events;
        this.intervalSeconds = Math.max(5, intervalSeconds);
        this.acceptTimeout = Duration.ofMinutes(Math.max(0, acceptTimeoutMinutes));
        this.mergeWaitTimeout = Duration.ofMinutes(Math.max(0, mergeWaitTimeoutMinutes));
    }

    /** One company's rows, as the to-do page should hear them. */
    void check() {
        Instant now = Instant.now();
        Instant cutoff = now.minus(FRESH);
        for (Task t : tasks.listTasks()) {
            if (t.createdBy() == null || (t.updatedAt() != null && t.updatedAt().isBefore(cutoff))) {
                continue;
            }
            if (t.assigneeType() == AssigneeType.USER && t.humanState() != null) {
                if (overdue(t, now)) {
                    long hours = Math.max(1, Duration.between(t.updatedAt(), now).toHours());
                    events.publishEvent(new NoticeEvents.HumanTaskOverdue(t.id(), t.createdBy(), t.title(),
                            t.assigneeUserId(), hours));
                } else {
                    events.publishEvent(new NoticeEvents.HumanTaskChanged(t.id(), t.createdBy(), t.title(),
                            t.assigneeUserId(), t.humanState().name().toLowerCase(Locale.ROOT), t.error()));
                }
            }
            if (t.mergeState() == MergeState.PENDING) {
                Instant since = t.mergeRequestedAt() != null ? t.mergeRequestedAt() : t.updatedAt();
                if (mergeOverdue(since, now)) {
                    long hours = Math.max(1, Duration.between(since, now).toHours());
                    events.publishEvent(new NoticeEvents.TaskMergeOverdue(t.id(), t.createdBy(), t.title(), where(t),
                            hours));
                } else {
                    events.publishEvent(new NoticeEvents.TaskMergeWaiting(t.id(), t.createdBy(), t.title(), where(t)));
                }
            }
        }
    }

    /** Handed to a person and still waiting to be accepted past the limit (a timeout of zero turns it off). */
    private boolean overdue(Task t, Instant now) {
        return !acceptTimeout.isZero() && t.humanState() == HumanTaskState.ASSIGNED
                && t.updatedAt() != null && t.updatedAt().isBefore(now.minus(acceptTimeout));
    }

    /** A delivery waiting for its merge past the limit (a timeout of zero turns it off). */
    private boolean mergeOverdue(Instant since, Instant now) {
        return !mergeWaitTimeout.isZero() && since != null && since.isBefore(now.minus(mergeWaitTimeout));
    }

    /** Where the delivery waits: the branch it was made on, else its repository. */
    private static String where(Task t) {
        return t.branch() == null || t.branch().isBlank() ? t.repo() : t.branch();
    }

    @Override
    public void start() {
        running = true;
        ticker.scheduleWithFixedDelay(() -> com.superagent.cluster.ClusterJobs.run(cluster, "job:human-task-notices",
                Duration.ofSeconds(intervalSeconds * 3), () -> companies.forEach(() -> {
            try {
                check();
            } catch (RuntimeException e) {
                log.warn("human task notices failed (will retry next tick): {}", e.getMessage());
            }
        })), 5, intervalSeconds, TimeUnit.SECONDS);
    }

    @Override
    public void stop() {
        running = false;
        ticker.shutdownNow();
    }

    @Override
    public boolean isRunning() {
        return running;
    }
}
