package com.superagent.notify;

import com.superagent.core.channel.ChannelOutboxStore;
import com.superagent.core.notify.NotificationDetector;
import com.superagent.core.notify.NotificationMessage;
import com.superagent.core.notify.NotificationPublisher;
import com.superagent.core.notify.NotificationSeverity;
import com.superagent.core.notify.NotificationStore;
import com.superagent.core.task.TaskStore;
import com.superagent.core.tenant.CompanyStore;
import com.superagent.core.tenant.TenantContext;
import com.superagent.core.usage.UsageAggregateQuery;
import com.superagent.core.usage.UsageBucket;
import com.superagent.core.usage.UsageRecord;
import com.superagent.core.usage.UsageStore;
import com.superagent.core.worker.WorkerStore;
import com.superagent.platform.settings.SettingsService;
import com.superagent.platform.tenant.QuotaService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** P1 detectors: token use jump against the week before, and the channel outbox backing up. */
class NotifyDetectorsTest {

    private final NotificationStore store = mock(NotificationStore.class);
    private final NotificationPublisher publisher = mock(NotificationPublisher.class);
    private final WorkerStore workers = mock(WorkerStore.class);
    private final TaskStore tasks = mock(TaskStore.class);
    private final CompanyStore companies = mock(CompanyStore.class);
    private final UsageStore usage = mock(UsageStore.class);
    private final ChannelOutboxStore outbox = mock(ChannelOutboxStore.class);
    private final SettingsService settings = mock(SettingsService.class);
    private final QuotaService quota = mock(QuotaService.class);
    private final NotifyDetectors detectors = new NotifyDetectors(store, publisher, workers, tasks, companies,
            new NotifyProperties(), usage, outbox, settings, quota);

    @BeforeEach
    void defaults() {
        when(store.detector(anyString())).thenReturn(Optional.empty());
        when(workers.list()).thenReturn(List.of());
        when(tasks.listTasks()).thenReturn(List.of());
        when(settings.reportingZone(any())).thenReturn(ZoneId.of("UTC"));
        when(outbox.backlog()).thenReturn(new ChannelOutboxStore.Backlog(0, null));
        when(quota.limits()).thenReturn(new QuotaService.Limits(0, 0, 0));
        when(quota.spentThisMonthUsd()).thenReturn(0.0);
        detectors(disabled("worker_offline"), disabled("task_backlog"), disabled("token_surge"),
                disabled("outbox_backlog"), disabled("disk_usage"), disabled("run_anomaly"),
                disabled("quota_runout"));
    }

    @AfterEach
    void clear() {
        TenantContext.clear();
    }

    private void detectors(NotificationDetector... rows) {
        for (NotificationDetector row : rows) {
            when(store.detector(row.key())).thenReturn(Optional.of(row));
        }
    }

    private static NotificationDetector disabled(String key) {
        return new NotificationDetector(key, false, "{}", 60, null, null);
    }

    private static NotificationDetector enabled(String key, String threshold) {
        return new NotificationDetector(key, true, threshold, 60, null, null);
    }

    private void run() {
        TenantContext.run("acme", detectors::run);
    }

    @Test
    void tokenSurgeRaisesAnAlertWhenTodayDoublesTheWeekAndExceedsTheFloor() {
        detectors(enabled("token_surge", "{\"ratio\":2.0,\"minTokens\":1000}"));
        LocalDate today = LocalDate.now(ZoneOffset.UTC);
        List<UsageBucket> buckets = new ArrayList<>();
        for (int daysAgo = 1; daysAgo <= 7; daysAgo++) {
            buckets.add(bucket(today.minusDays(daysAgo), 1_000));
        }
        buckets.add(bucket(today, 5_000));
        when(usage.aggregate(any(UsageAggregateQuery.class))).thenReturn(buckets);

        run();

        ArgumentCaptor<NotificationMessage> sent = ArgumentCaptor.forClass(NotificationMessage.class);
        verify(publisher).publish(sent.capture());
        assertThat(sent.getValue().source()).isEqualTo("usage");
        assertThat(sent.getValue().severity()).isEqualTo(NotificationSeverity.MINOR);
        assertThat(sent.getValue().fingerprint()).isEqualTo("usage:tokens");
        assertThat(sent.getValue().title()).contains("5000", "5.0");
        verify(publisher, never()).resolve(anyString(), anyString());
    }

    @Test
    void tokenSurgeResolvesOnceTodayIsBackNearTheWeek() {
        detectors(enabled("token_surge", "{\"ratio\":2.0,\"minTokens\":1000}"));
        LocalDate today = LocalDate.now(ZoneOffset.UTC);
        List<UsageBucket> buckets = new ArrayList<>();
        for (int daysAgo = 1; daysAgo <= 7; daysAgo++) {
            buckets.add(bucket(today.minusDays(daysAgo), 1_000));
        }
        buckets.add(bucket(today, 1_200));
        when(usage.aggregate(any(UsageAggregateQuery.class))).thenReturn(buckets);

        run();

        verify(publisher, never()).publish(any());
        verify(publisher).resolve("usage:tokens", "今日 token 消耗已回到正常范围（1200）。");
    }

    @Test
    void tokenSurgeIgnoresASmallJumpBelowTheFloor() {
        detectors(enabled("token_surge", "{\"ratio\":2.0,\"minTokens\":1000}"));
        LocalDate today = LocalDate.now(ZoneOffset.UTC);
        when(usage.aggregate(any(UsageAggregateQuery.class))).thenReturn(List.of(
                bucket(today.minusDays(1), 100), bucket(today, 300)));

        run();

        verify(publisher, never()).publish(any());
        verify(publisher).resolve("usage:tokens", "今日 token 消耗已回到正常范围（300）。");
    }

    @Test
    void aDisabledTokenDetectorDoesNotReadUsage() {
        run();

        verify(usage, never()).aggregate(any());
        verify(publisher, never()).publish(any());
    }

    @Test
    void outboxBacklogRaisesAnAlertAtTheCountThreshold() {
        detectors(enabled("outbox_backlog", "{\"count\":2,\"minutes\":10}"));
        when(outbox.backlog()).thenReturn(new ChannelOutboxStore.Backlog(2, Instant.now()));

        run();

        ArgumentCaptor<NotificationMessage> sent = ArgumentCaptor.forClass(NotificationMessage.class);
        verify(publisher).publish(sent.capture());
        assertThat(sent.getValue().source()).isEqualTo("channel");
        assertThat(sent.getValue().severity()).isEqualTo(NotificationSeverity.MINOR);
        assertThat(sent.getValue().fingerprint()).isEqualTo("channel:outbox:backlog");
        assertThat(sent.getValue().title()).contains("2");
    }

    @Test
    void outboxBacklogRaisesAnAlertWhenTheOldestPendingRowIsStale() {
        detectors(enabled("outbox_backlog", "{\"count\":100,\"minutes\":10}"));
        when(outbox.backlog()).thenReturn(
                new ChannelOutboxStore.Backlog(1, Instant.now().minus(Duration.ofMinutes(11))));

        run();

        ArgumentCaptor<NotificationMessage> sent = ArgumentCaptor.forClass(NotificationMessage.class);
        verify(publisher).publish(sent.capture());
        assertThat(sent.getValue().body()).contains("已等待 11 分钟");
    }

    @Test
    void outboxBacklogResolvesWhenTheQueueDrains() {
        detectors(enabled("outbox_backlog", "{\"count\":2,\"minutes\":10}"));

        run();

        verify(publisher, never()).publish(any());
        verify(publisher).resolve("channel:outbox:backlog", "渠道出站队列已恢复正常（等待 0 条）。");
    }

    @Test
    void diskUsageRaisesACriticalAlertAboveTheCriticalThreshold() {
        detectors(enabled("disk_usage", "{\"warn\":85,\"critical\":95}"));
        long gib = 1024L * 1024 * 1024;
        detectors.setDiskProbe(path -> new NotifyDetectors.DiskSnapshot(96.0, 4 * gib, 100 * gib));

        run();

        ArgumentCaptor<NotificationMessage> sent = ArgumentCaptor.forClass(NotificationMessage.class);
        verify(publisher).publish(sent.capture());
        assertThat(sent.getValue().source()).isEqualTo("capacity");
        assertThat(sent.getValue().severity()).isEqualTo(NotificationSeverity.CRITICAL);
        assertThat(sent.getValue().fingerprint()).isEqualTo("capacity:disk");
        assertThat(sent.getValue().title()).contains("96.0%");
    }

    @Test
    void diskUsageRaisesAWarningBetweenTheThresholds() {
        detectors(enabled("disk_usage", "{\"warn\":85,\"critical\":95}"));
        detectors.setDiskProbe(path -> new NotifyDetectors.DiskSnapshot(86.5, 1, 2));

        run();

        ArgumentCaptor<NotificationMessage> sent = ArgumentCaptor.forClass(NotificationMessage.class);
        verify(publisher).publish(sent.capture());
        assertThat(sent.getValue().severity()).isEqualTo(NotificationSeverity.MINOR);
        assertThat(sent.getValue().title()).contains("86.5%");
    }

    @Test
    void diskUsageResolvesWhenBackUnderTheWarningThreshold() {
        detectors(enabled("disk_usage", "{\"warn\":85,\"critical\":95}"));
        detectors.setDiskProbe(path -> new NotifyDetectors.DiskSnapshot(70.0, 1, 2));

        run();

        verify(publisher, never()).publish(any());
        verify(publisher).resolve("capacity:disk", "数据目录磁盘使用率已恢复正常（70.0%）。");
    }

    @Test
    void aRunOverTheDailyShareIsReportedAsInfoNotice() {
        detectors(enabled("run_anomaly", "{\"ratio\":0.1,\"minUsd\":0.5,\"windowMinutes\":10}"));
        when(usage.aggregate(any(UsageAggregateQuery.class))).thenReturn(
                List.of(costBucket(LocalDate.now(ZoneOffset.UTC), 100.0)));
        when(usage.between(isNull(), any(Instant.class), any(Instant.class))).thenReturn(List.of(
                runRecord("r-high", 20.0), runRecord("r-low", 5.0)));

        run();

        ArgumentCaptor<NotificationMessage> sent = ArgumentCaptor.forClass(NotificationMessage.class);
        verify(publisher, times(1)).publish(sent.capture());
        NotificationMessage message = sent.getValue();
        assertThat(message.kind().name()).isEqualTo("NOTICE");
        assertThat(message.severity()).isEqualTo(NotificationSeverity.INFO);
        assertThat(message.source()).isEqualTo("usage");
        assertThat(message.fingerprint()).isEqualTo("usage:run:r-high");
        assertThat(message.title()).contains("20.00", "10%");
        assertThat(message.body()).contains("model", "u1", "100.00", "10.00");
    }

    @Test
    void aRunBelowTheShareAndFloorIsNotReported() {
        detectors(enabled("run_anomaly", "{\"ratio\":0.1,\"minUsd\":0.5,\"windowMinutes\":10}"));
        when(usage.aggregate(any(UsageAggregateQuery.class))).thenReturn(
                List.of(costBucket(LocalDate.now(ZoneOffset.UTC), 100.0)));
        when(usage.between(isNull(), any(Instant.class), any(Instant.class))).thenReturn(List.of(
                runRecord("r-low", 5.0)));

        run();

        verify(publisher, never()).publish(any());
    }

    @Test
    void aBudgetThatCannotCoverThreeDaysRaisesAWarning() {
        detectors(enabled("quota_runout", "{\"days\":3}"));
        when(quota.limits()).thenReturn(new QuotaService.Limits(0, 0, 100.0));
        when(quota.spentThisMonthUsd()).thenReturn(90.0);
        when(usage.aggregate(any(UsageAggregateQuery.class))).thenReturn(
                List.of(costBucket(LocalDate.now(ZoneOffset.UTC), 30.0)));

        run();

        ArgumentCaptor<NotificationMessage> sent = ArgumentCaptor.forClass(NotificationMessage.class);
        verify(publisher).publish(sent.capture());
        assertThat(sent.getValue().source()).isEqualTo("usage");
        assertThat(sent.getValue().severity()).isEqualTo(NotificationSeverity.MINOR);
        assertThat(sent.getValue().fingerprint()).isEqualTo("usage:budget_runout");
        assertThat(sent.getValue().title()).contains("3 天");
    }

    @Test
    void aBudgetWithEnoughLeftResolvesTheRunoutAlert() {
        detectors(enabled("quota_runout", "{\"days\":3}"));
        when(quota.limits()).thenReturn(new QuotaService.Limits(0, 0, 100.0));
        when(quota.spentThisMonthUsd()).thenReturn(10.0);
        when(usage.aggregate(any(UsageAggregateQuery.class))).thenReturn(
                List.of(costBucket(LocalDate.now(ZoneOffset.UTC), 30.0)));

        run();

        verify(publisher, never()).publish(any());
        verify(publisher).resolve("usage:budget_runout",
                "公司月度预算还有余量（剩余 $90.00，最近 3 天日均 $10.00）。");
    }

    private static UsageBucket costBucket(LocalDate day, double costUsd) {
        return new UsageBucket(day.toString(), null, null, null, null, null, "model", null, null,
                0, 0, 0, 0, 0, 0, 1, 1, costUsd, 0, Instant.now());
    }

    private static UsageRecord runRecord(String id, double costUsd) {
        return new UsageRecord(id, Instant.now(), "u1", "chat", null, null, "s1", "claude", "model",
                1_000, 0, 0, 0, 500, 0, 0, costUsd, null);
    }

    private static UsageBucket bucket(LocalDate day, long tokens) {
        return new UsageBucket(day.toString(), null, null, null, null, null, "model", null, null,
                tokens, 0, 0, 0, 0, 0, 1, 1, 0.0, 0, Instant.now());
    }
}
