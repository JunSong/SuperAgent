package com.superagent.worker.hub;

import com.superagent.core.error.BusyException;
import com.superagent.core.process.IdleProcesses;
import com.superagent.core.process.RunQueue;
import com.superagent.core.worker.Worker;
import com.superagent.core.worker.WorkerStore;
import com.superagent.worker.remote.WorkerLink;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

/**
 * Room on a Worker for one more process (v0.4 §5): each process started there takes one of its capacity's places until
 * it ends, kept CLIs too, since they hold its memory. And one company at a time, unless its isolation is strong enough
 * for companies to share it (v0.4: not Docker, nor bubblewrap; gVisor, with stage 6's plugins). A Worker that's full,
 * or busy with another company, first closes the kept CLIs idle on it; then the start waits, as long as
 * {@link RunQueue} says (a conversation's turn a minute, anything else until it can start).
 */
@Component
public class WorkerRoom {

    private static final Logger log = LoggerFactory.getLogger(WorkerRoom.class);
    static final String BUSY = "运行环境忙：执行机器都满了，请稍后再试";
    /** Isolation under which companies' runs may share a Worker at once. */
    static final Set<String> MIXES = Set.of("gvisor");
    private static final long POLL_MILLIS = 200;

    private final WorkerStore workers;
    private final ObjectProvider<IdleProcesses> idle;
    /** Places taken for starts still on their way (not yet among the link's runs), by Worker, then company. */
    private final Map<String, Map<String, Integer>> starting = new HashMap<>();

    public WorkerRoom(WorkerStore workers, ObjectProvider<IdleProcesses> idle) {
        this.workers = workers;
        this.idle = idle;
    }

    /** Whether runs of different companies may be on {@code w} at once. */
    static boolean mixes(Worker w) {
        return MIXES.contains(w.isolation());
    }

    /**
     * Takes a place on {@code link}'s Worker for a run of {@code company}, waiting for one; {@link #taken} once the start
     * is answered.
     */
    void take(WorkerLink link, String company) throws IOException {
        String worker = link.worker();
        Worker w = workers.find(worker).orElse(null);
        int capacity = w == null ? 1 : Math.max(1, w.capacity());
        boolean mixes = w != null && mixes(w);
        Duration wait = RunQueue.current();
        long deadline = wait == null ? Long.MAX_VALUE : System.nanoTime() + wait.toNanos();
        boolean closedIdle = false;
        while (true) {
            String why;
            synchronized (this) {
                Map<String, Integer> on = starting.getOrDefault(worker, Map.of());
                int used = link.running() + on.values().stream().mapToInt(Integer::intValue).sum();
                boolean other = !mixes && (link.runsOtherThan(company)
                        || on.keySet().stream().anyMatch(c -> !c.equals(company)));
                if (used < capacity && !other) {
                    starting.computeIfAbsent(worker, k -> new HashMap<>()).merge(company, 1, Integer::sum);
                    return;
                }
                why = other ? "busy with another company" : "full (" + used + " of " + capacity + ")";
            }
            if (!closedIdle) {
                closedIdle = true;
                int closed = idle.orderedStream().mapToInt(p -> p.closeIdle(worker)).sum();
                log.info("Worker {} is {}: closed {} idle process(es), waiting", worker, why, closed);
                continue;
            }
            if (System.nanoTime() >= deadline) {
                throw new BusyException(BUSY);
            }
            try {
                Thread.sleep(POLL_MILLIS); // a place frees when a process's exit comes back: no event to wait on here
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("interrupted while waiting for room on Worker " + worker, e);
            }
        }
    }

    /** The start {@link #take} made a place for was answered: it's among the link's runs now, or never ran. */
    synchronized void taken(String worker, String company) {
        Map<String, Integer> on = starting.get(worker);
        if (on != null) {
            on.computeIfPresent(company, (c, n) -> n <= 1 ? null : n - 1);
            if (on.isEmpty()) {
                starting.remove(worker);
            }
        }
    }

    /** Whether a run of {@code company} could start on {@code link}'s Worker now as far as other companies go. */
    synchronized boolean freeOfOthers(WorkerLink link, Worker w, String company) {
        return mixes(w) || !link.runsOtherThan(company)
                && starting.getOrDefault(w.id(), Map.of()).keySet().stream().allMatch(company::equals);
    }

    /** Tests: places taken by starts on their way. */
    synchronized int starting(String worker) {
        return starting.getOrDefault(worker, Map.of()).values().stream().mapToInt(Integer::intValue).sum();
    }
}
