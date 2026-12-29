package com.superagent.worker.hub;

import com.superagent.core.chat.AgentType;
import com.superagent.core.notify.NotificationDetector;
import com.superagent.core.notify.NotificationMessage;
import com.superagent.core.notify.NotificationPublisher;
import com.superagent.core.notify.NotificationSeverity;
import com.superagent.core.notify.NotificationStore;
import com.superagent.core.task.Task;
import com.superagent.core.task.TaskSource;
import com.superagent.core.task.TaskStatus;
import com.superagent.core.task.TaskStore;
import com.superagent.core.tenant.Company;
import com.superagent.core.tenant.CompanyStore;
import com.superagent.core.tenant.TenantContext;
import com.superagent.core.worker.Worker;
import com.superagent.core.worker.WorkerStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Worker capacity: when online Workers have no room left, or the queue has grown past its threshold. */
class WorkerCapacityDetectorTest {

    private final NotificationStore store = mock(NotificationStore.class);
    private final NotificationPublisher publisher = mock(NotificationPublisher.class);
    private final WorkerStore workers = mock(WorkerStore.class);
    private final WorkerRegistry registry = mock(WorkerRegistry.class);
    private final TaskStore tasks = mock(TaskStore.class);
    private final CompanyStore companies = mock(CompanyStore.class);
    private final WorkerCapacityDetector detector =
            new WorkerCapacityDetector(store, publisher, workers, registry, tasks, companies);

    @BeforeEach
    void defaults() {
        when(store.detector(anyString())).thenReturn(Optional.empty());
        when(workers.list()).thenReturn(List.of());
        when(tasks.listTasks()).thenReturn(List.of());
    }

    @AfterEach
    void clear() {
        TenantContext.clear();
    }

    private void enabled(String threshold) {
        when(store.detector("worker_capacity")).thenReturn(Optional.of(
                new NotificationDetector("worker_capacity", true, threshold, 60, null, null)));
    }

    @Test
    void anOnlineWorkerWithNoRoomRaisesACapacityAlert() {
        enabled("{\"count\":20}");
        Worker worker = personal("w1", 1);
        when(workers.list()).thenReturn(List.of(worker));
        when(registry.runs("w1")).thenReturn(1);

        TenantContext.run("acme", detector::evaluate);

        ArgumentCaptor<NotificationMessage> sent = ArgumentCaptor.forClass(NotificationMessage.class);
        verify(publisher).publish(sent.capture());
        assertThat(sent.getValue().source()).isEqualTo("worker");
        assertThat(sent.getValue().severity()).isEqualTo(NotificationSeverity.MINOR);
        assertThat(sent.getValue().fingerprint()).isEqualTo("capacity:worker");
        assertThat(sent.getValue().title()).contains("容量已满");
        assertThat(sent.getValue().body()).contains("空闲 0");
    }

    @Test
    void freeCapacityResolvesTheCapacityAlert() {
        enabled("{\"count\":20}");
        when(workers.list()).thenReturn(List.of(personal("w1", 2)));
        when(registry.runs("w1")).thenReturn(1);

        TenantContext.run("acme", detector::evaluate);

        verify(publisher, never()).publish(any());
        verify(publisher).resolve("capacity:worker", "Worker 有空闲容量（空闲 1 个槽位，等待任务 0 个）。");
    }

    @Test
    void pendingTasksAboveTheQueueThresholdRaiseAnAlertEvenWithFreeRoom() {
        enabled("{\"count\":20}");
        when(workers.list()).thenReturn(List.of(personal("w1", 2)));
        List<Task> queued = new ArrayList<>();
        for (int i = 0; i < 21; i++) {
            queued.add(pending("t" + i));
        }
        when(tasks.listTasks()).thenReturn(queued);

        TenantContext.run("acme", detector::evaluate);

        ArgumentCaptor<NotificationMessage> sent = ArgumentCaptor.forClass(NotificationMessage.class);
        verify(publisher).publish(sent.capture());
        assertThat(sent.getValue().title()).contains("21", "20");
        assertThat(sent.getValue().body()).contains("空闲 2");
    }

    @Test
    void aDisabledDetectorDoesNotReadWorkersOrPublish() {
        when(store.detector("worker_capacity")).thenReturn(Optional.of(
                new NotificationDetector("worker_capacity", false, "{}", 60, null, null)));

        TenantContext.run("acme", detector::evaluate);

        verify(workers, never()).list();
        verify(publisher, never()).publish(any());
        verify(publisher, never()).resolve(anyString(), anyString());
    }

    @Test
    void sharedWorkersOnlyAlertTheOperatorCompany() {
        enabled("{\"count\":20}");
        Worker shared = new Worker("s1", Worker.Kind.SHARED, "Shared", "bwrap", 1, Worker.State.ONLINE, "1.0", "{}",
                Instant.now(), Instant.now());
        when(workers.list()).thenReturn(List.of(shared));
        when(registry.runs("s1")).thenReturn(1);

        TenantContext.run("acme", detector::evaluate);
        verify(publisher, never()).publish(any());

        TenantContext.run(Company.DEFAULT_ID, detector::evaluate);
        verify(publisher).publish(any());
    }

    private static Worker personal(String id, int capacity) {
        return new Worker(id, Worker.Kind.PERSONAL, "Ada", "bwrap", capacity, Worker.State.ONLINE, "1.0", "{}",
                Instant.now(), Instant.now(), "acme", "u1");
    }

    private static Task pending(String id) {
        return new Task(id, "task", "brief", TaskSource.WEB_CHAT, null, null, "general", TaskStatus.PENDING, 0,
                BigDecimal.ZERO, null, AgentType.CLAUDE, null, "acme", null, Instant.now(), null, null,
                Instant.now(), null);
    }
}
