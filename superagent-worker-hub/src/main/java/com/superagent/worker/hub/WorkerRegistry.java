package com.superagent.worker.hub;

import com.superagent.worker.remote.WorkerLink;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * The Workers connected now, by id: one connection each (a newer one replaces the older). A Worker's link
 * outlives a connection: after a drop (or three missed heartbeats) what runs on it waits {@link #GRACE_SECONDS} for it
 * to connect again and resume; only then does it end as lost. Revoking ends it at once.
 */
@Component
public class WorkerRegistry implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(WorkerRegistry.class);

    static final int HEARTBEAT_SECONDS = 10;
    static final int GRACE_SECONDS = 300;

    private final Map<String, WorkerConnection> online = new ConcurrentHashMap<>();
    private final Map<String, WorkerLink> links = new ConcurrentHashMap<>();
    private final ScheduledExecutorService sweeper = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "worker-heartbeats");
        t.setDaemon(true);
        return t;
    });
    private final Duration silence;
    private final Duration grace;

    public WorkerRegistry() {
        this(Duration.ofSeconds(3L * HEARTBEAT_SECONDS), Duration.ofSeconds(GRACE_SECONDS));
    }

    WorkerRegistry(Duration silence) {
        this(silence, Duration.ofSeconds(GRACE_SECONDS));
    }

    /** Tests: a short silence and grace. */
    WorkerRegistry(Duration silence, Duration grace) {
        this.silence = silence;
        this.grace = grace;
        long every = Math.max(1, silence.toMillis() / 3);
        sweeper.scheduleWithFixedDelay(this::sweep, every, every, TimeUnit.MILLISECONDS);
    }

    private final java.util.List<java.util.function.BiConsumer<WorkerLink, java.time.Instant>> returns =
            new java.util.concurrent.CopyOnWriteArrayList<>();

    /** {@code r} hears of each known Worker that connects again: its link, and when it was last seen before. */
    public void onReturn(java.util.function.BiConsumer<WorkerLink, java.time.Instant> r) {
        returns.add(r);
    }

    void returned(WorkerLink link, java.time.Instant seenBefore) {
        returns.forEach(r -> r.accept(link, seenBefore));
    }

    void attach(WorkerConnection c) {
        WorkerConnection before = online.put(c.workerId(), c);
        if (before != null && before != c) {
            log.info("Worker {} connected again: closing its previous connection", c.workerId());
            before.close();
        }
    }

    private volatile WorkerLink.Asks asks; // null in tests: what a Worker asks goes unanswered

    /** Looked up when asked, not at start: the gateway needs the keys, which need the model checks, which need this. */
    @org.springframework.beans.factory.annotation.Autowired
    void setGateway(org.springframework.beans.factory.ObjectProvider<com.superagent.core.gateway.WorkerGateway> gateway,
                    org.springframework.beans.factory.ObjectProvider<com.superagent.core.worker.WorkerStore> workers) {
        this.asks = (worker, ask) -> {
            com.superagent.core.gateway.WorkerGateway g = gateway.getIfAvailable();
            return g == null ? null : new GatewayAsks(g, workers.getIfAvailable()).answer(worker, ask);
        };
    }

    private volatile com.superagent.core.process.RunAdoption adoption = key -> false; // tests: none wanted back

    /** Who says which runs of an earlier control plane are wanted back; looked up when a Worker says what it still has. */
    @org.springframework.beans.factory.annotation.Autowired
    void setAdoption(org.springframework.beans.factory.ObjectProvider<com.superagent.core.process.RunAdoption> adoption) {
        this.adoption = key -> {
            com.superagent.core.process.RunAdoption a = adoption.getIfAvailable();
            return a != null && a.wanted(key);
        };
    }

    /** The Worker's link: the one its runs wait on across a drop, else a new one. */
    WorkerLink linkFor(String worker) {
        return links.computeIfAbsent(worker, k -> {
            WorkerLink link = new WorkerLink(worker);
            link.asks(asks);
            link.adoption(adoption);
            return link;
        });
    }

    /** Its connection ended: what runs on it waits for it to come back within the grace, else ends as lost. */
    void detach(WorkerConnection c) {
        String key = c.workerId();
        if (!online.remove(key, c)) {
            return; // replaced by a newer connection, which has the link
        }
        WorkerLink link = links.get(key);
        if (link == null) {
            return;
        }
        link.detached();
        if (!link.busy()) {
            links.remove(key, link);
            return;
        }
        sweeper.schedule(() -> {
            if (!online.containsKey(key) && links.remove(key, link)) {
                log.warn("Worker {} not back within {}s: its runs ended unseen", c.workerId(), grace.toSeconds());
                link.closed();
            }
        }, grace.toMillis(), TimeUnit.MILLISECONDS);
    }

    /** The link to a Worker, if it's connected. */
    public Optional<WorkerLink> link(String worker) {
        return Optional.ofNullable(online.get(worker)).map(WorkerConnection::link);
    }

    /** The Workers connected now. */
    public List<String> online() {
        return List.copyOf(online.keySet());
    }

    /** Its processes as of its last heartbeat; 0 when it isn't connected. */
    public int running(String worker) {
        WorkerConnection c = online.get(worker);
        return c == null ? 0 : c.running();
    }

    /** Its last heartbeat while connected (with its machine's load, since 1.10); empty when it isn't connected. */
    public Optional<com.superagent.worker.protocol.Message.Heartbeat> lastBeat(String worker) {
        return Optional.ofNullable(online.get(worker)).map(WorkerConnection::lastBeat);
    }

    /** Revoked: told so and disconnected now, and what ran on it ends as lost (no grace). */
    public void disconnect(String worker) {
        String key = worker;
        WorkerLink link = links.remove(key);
        if (link != null) {
            link.closed();
        }
        WorkerConnection c = online.remove(key);
        if (c != null) {
            c.revoked();
        }
    }

    private void sweep() {
        Instant before = Instant.now().minus(silence);
        online.values().stream().filter(c -> c.lastHeard().isBefore(before)).forEach(c -> {
            log.warn("Worker {} silent since {}: counted as dropped", c.workerId(), c.lastHeard());
            detach(c);
            c.close();
        });
    }

    @Override
    public void close() {
        sweeper.shutdownNow();
        online.values().forEach(WorkerConnection::close);
        online.clear();
        links.values().forEach(WorkerLink::closed);
        links.clear();
    }
}
