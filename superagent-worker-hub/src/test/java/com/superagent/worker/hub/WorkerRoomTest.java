package com.superagent.worker.hub;

import com.superagent.core.error.BusyException;
import com.superagent.core.process.IdleProcesses;
import com.superagent.core.process.RunQueue;
import com.superagent.core.worker.Worker;
import com.superagent.worker.remote.WorkerLink;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** v0.4 §5: a full Worker first closes what's idle on it, then a start waits for room as long as its caller may. */
class WorkerRoomTest {

    private final InMemoryWorkerStore store = new InMemoryWorkerStore();
    private final List<String> closedOn = new CopyOnWriteArrayList<>();

    private WorkerRoom room() {
        StaticListableBeanFactory beans = new StaticListableBeanFactory();
        beans.addBean("idle", (IdleProcesses) worker -> {
            closedOn.add(worker);
            return 0;
        });
        return new WorkerRoom(store, beans.getBeanProvider(IdleProcesses.class));
    }

    private WorkerLink worker(int capacity) {
        return worker(capacity, "none");
    }

    private WorkerLink worker(int capacity, String isolation) {
        String id = "w-" + UUID.randomUUID();
        store.create(new Worker(id, Worker.Kind.SHARED, id, isolation, capacity, Worker.State.ONLINE, "0.1.0", "{}",
                Instant.now(), Instant.now()), "h-" + id);
        return new WorkerLink(id);
    }

    @Test
    void aConversationWaitsAMinuteAtMostWhileATaskWaitsUntilThereIsRoom() throws Exception {
        WorkerRoom room = room();
        WorkerLink full = worker(1);
        room.take(full, "acme");

        assertThatThrownBy(() -> RunQueue.within(Duration.ofMillis(300), () -> {
            try {
                room.take(full, "acme");
            } catch (java.io.IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
        })).isInstanceOf(BusyException.class).hasMessageContaining("运行环境忙");
        assertThat(closedOn).as("what was idle on it was closed first").containsExactly(full.worker());

        CompletableFuture<Void> task = CompletableFuture.runAsync(() -> {
            try {
                room.take(full, "acme"); // no limit: a task queues
            } catch (java.io.IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
        });
        Thread.sleep(500);
        assertThat(task).as("still waiting").isNotDone();
        room.taken(full.worker(), "acme"); // the first start's process ended (here: its place given back)
        task.get(5, TimeUnit.SECONDS);
        assertThat(room.starting(full.worker())).isEqualTo(1);

        WorkerLink other = worker(2);
        room.take(other, "acme");
        room.take(other, "acme");
        assertThat(room.starting(other.worker())).as("its own room, two places").isEqualTo(2);
    }

    /** v0.4 §5: without strong isolation, one company at a time; with it (gVisor), companies share a Worker. */
    @Test
    void aWorkerWithoutStrongIsolationRunsOneCompanyAtATime() throws Exception {
        WorkerRoom room = room();
        WorkerLink bwrap = worker(4, "bwrap");
        room.take(bwrap, "acme");
        room.take(bwrap, "acme"); // the same company: room for it
        assertThatThrownBy(() -> RunQueue.within(Duration.ofMillis(300), () -> {
            try {
                room.take(bwrap, "beta");
            } catch (java.io.IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
        })).isInstanceOf(BusyException.class);
        assertThat(closedOn).containsExactly(bwrap.worker());

        CompletableFuture<Void> beta = CompletableFuture.runAsync(() -> {
            try {
                room.take(bwrap, "beta");
            } catch (java.io.IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
        });
        room.taken(bwrap.worker(), "acme");
        Thread.sleep(400);
        assertThat(beta).as("acme still has one there").isNotDone();
        room.taken(bwrap.worker(), "acme");
        beta.get(5, TimeUnit.SECONDS);

        WorkerLink gvisor = worker(4, "gvisor");
        room.take(gvisor, "acme");
        room.take(gvisor, "beta");
        assertThat(room.starting(gvisor.worker())).isEqualTo(2);
    }
}
