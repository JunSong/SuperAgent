package com.superagent.worker.remote;

import com.superagent.worker.protocol.Channel;
import com.superagent.worker.protocol.Message;

import java.io.IOException;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * The control plane's end of one connection to a Worker: requests out, and what comes back routed to whoever waits
 * for it (a start's answer, a process's output and exit, a workspace call's result).
 */
public final class WorkerLink implements Channel.Receiver {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(WorkerLink.class);

    /** How long a start may go unanswered before it counts as never run (the dispatch rule). */
    static final Duration START_ANSWER = Duration.ofSeconds(10);
    static final Duration CALL_ANSWER = Duration.ofSeconds(60);

    private final String worker;
    private volatile Channel channel;
    private final Map<String, RemoteProcess> runs = new ConcurrentHashMap<>();
    private final Map<String, CompletableFuture<Message>> starts = new ConcurrentHashMap<>();
    private final Map<String, CompletableFuture<Message.WsResult>> calls = new ConcurrentHashMap<>();
    /** Ends asked for while the connection was down: sent once it's back. */
    private final java.util.Queue<Message> held = new java.util.concurrent.ConcurrentLinkedQueue<>();
    /** The runs it had when the connection came back: what the Worker's resume speaks for (not runs started since). */
    private volatile java.util.Set<String> unresumed = java.util.Set.of();
    /**
     * Done once the Worker said which runs it still has after this connection came up: until then no new run starts,
     * so none starts in a workspace beside one of an earlier control plane's runs before that one is ended.
     */
    private volatile CompletableFuture<Void> resumed = new CompletableFuture<>();
    /** How long a start waits for that (a Worker always sends it at once, since 1.8). */
    static final Duration RESUME_WAIT = Duration.ofSeconds(10);

    public WorkerLink(String worker) {
        this.worker = worker;
    }

    /** How long a run of an earlier control plane is held for its turn to take back before it's ended. */
    static final Duration HELD_FOR = Duration.ofMinutes(10);
    private static final java.util.concurrent.ScheduledExecutorService HOLDS = java.util.concurrent.Executors
            .newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "worker-held-runs");
                t.setDaemon(true);
                return t;
            });

    private volatile com.superagent.core.process.RunAdoption adoption;
    /** Runs of an earlier control plane held for their turns to take back: run → its company, and its end if not. */
    private final Map<String, Held> holding = new ConcurrentHashMap<>();

    private record Held(String company, java.util.concurrent.ScheduledFuture<?> end) {
    }

    /** Who says which runs of an earlier control plane are wanted back (none set: each is ended, as before). */
    public void adoption(com.superagent.core.process.RunAdoption adoption) {
        this.adoption = adoption;
    }

    /** What a Worker asks of the control plane on its own: its model gateway's keys and usage (protocol 1.16). */
    public interface Asks {
        /** The answer to {@code ask} from {@code worker}; null when nothing answers it. */
        Message answer(String worker, Message ask);
    }

    private volatile Asks asks;

    public void asks(Asks asks) {
        this.asks = asks;
    }

    /** Off the connection's thread (the answer may read the database); the answer goes back on the link. */
    private void asked(Message ask) {
        Asks a = asks;
        if (a == null) {
            return;
        }
        Thread.ofVirtual().start(() -> {
            Message answer;
            try {
                answer = a.answer(worker, ask);
            } catch (RuntimeException e) {
                log.warn("Worker {}: {} not answered: {}", worker, ask.getClass().getSimpleName(), e.toString());
                return;
            }
            if (answer != null) {
                sendQuietly(answer);
            }
        });
    }

    public String worker() {
        return worker;
    }

    /** The connection its messages go on: the first, or a new one after a drop (then what was held goes out). */
    public void attach(Channel channel) {
        unresumed = java.util.Set.copyOf(runs.keySet());
        if (resumed.isDone()) {
            resumed = new CompletableFuture<>();
        }
        this.channel = channel;
        for (Message m; (m = held.poll()) != null; ) {
            channel.send(m);
        }
    }

    /**
     * While the connection is down (or it drops as this is sent) an end (kill, terminate) waits for it to come back;
     * anything else fails, as an {@link IOException} like any other lost connection.
     */
    void send(Message m) throws IOException {
        Channel c = channel;
        if (c != null) {
            try {
                c.send(m);
                return;
            } catch (RuntimeException e) { // the carrier's way of saying it's closed
                if (!isEnd(m)) {
                    throw new IOException("the connection to Worker " + worker + " dropped: " + e.getMessage(), e);
                }
            }
        }
        if (isEnd(m)) {
            held.add(m);
            return;
        }
        throw new IOException("Worker " + worker + " is disconnected");
    }

    /** What waits for the connection to come back, rather than failing: ends of runs, and a departed employee's drop. */
    private static boolean isEnd(Message m) {
        return m instanceof Message.ProcKill || m instanceof Message.ProcTerminate || m instanceof Message.UserDrop;
    }

    /**
     * v0.4 §6: employee {@code user} (their directory there) left {@code company}: their workspaces and CLI session
     * caches on this Worker go. Held while the connection is down.
     */
    public void dropUser(String company, String user) throws IOException {
        send(new Message.UserDrop(company, user));
    }

    /** Its processes started from here that haven't ended. */
    public int running() {
        return runs.size();
    }

    /** Whether any of those runs for a company other than {@code company}. */
    public boolean runsOtherThan(String company) {
        return runs.values().stream().anyMatch(p -> p.company != null && !p.company.equals(company));
    }

    /** Whether runs are waiting on it (worth waiting for the Worker to come back). */
    public boolean busy() {
        return !runs.isEmpty();
    }

    @Override
    public void receive(Message m) {
        switch (m) {
            case Message.ProcAccepted a -> answered(a.run(), a);
            case Message.ProcRejected r -> answered(r.run(), r);
            case Message.ProcOutput o -> {
                RemoteProcess p = runs.get(o.run());
                if (p != null) {
                    p.output(o);
                }
            }
            case Message.ProcExit e -> {
                RemoteProcess p = runs.get(e.run());
                if (p != null && !p.behind(e) && runs.remove(e.run(), p)) {
                    p.exit(e);
                }
            }
            case Message.Resume r -> resume(r.runs(), r.held());
            case Message.GatewayKeyAsk g -> asked(g);
            case Message.GatewayUsed g -> asked(g);
            case Message.WsResult r -> {
                CompletableFuture<Message.WsResult> f = calls.remove(r.id());
                if (f != null) {
                    f.complete(r);
                }
            }
            default -> { } // not one a control plane is sent
        }
    }

    private void answered(String run, Message answer) {
        CompletableFuture<Message> f = starts.remove(run);
        if (f != null) {
            f.complete(answer);
        } else if (answer instanceof Message.ProcAccepted) {
            sendQuietly(new Message.ProcKill(run)); // started after we gave up on it: nobody would read it
        }
    }

    /** An end, or an acknowledgement that may be lost (output not acknowledged is sent again after a reconnect). */
    void sendQuietly(Message m) {
        try {
            send(m);
        } catch (IOException e) {
            // dropped: an end is held for the reconnect; an acknowledgement isn't needed
        }
    }

    /**
     * The connection dropped: starts and calls waiting for an answer fail (they can be tried again); runs wait for the
     * Worker to come back (see {@link #resume}) or for {@link #closed}.
     */
    public void detached() {
        channel = null;
        IOException gone = new IOException("the connection to Worker " + worker + " dropped");
        starts.forEach((run, f) -> {
            f.completeExceptionally(gone);
            runs.remove(run);
        });
        calls.values().forEach(f -> f.completeExceptionally(gone));
        starts.clear();
        calls.clear();
    }

    /**
     * Back: the runs it still has. Any other run of ours from before it came back ended unseen: its outcome is unknown.
     * A run started since (the resume may come after it) isn't the resume's to judge. A run it has that nobody here
     * waits for (an earlier control plane's, before a restart) is ended: nothing here would read it, and its task or
     * conversation starts again on its own, so it would work beside it in the same workspace.
     */
    void resume(java.util.List<String> still) {
        resume(still, java.util.List.of());
    }

    void resume(java.util.List<String> still, java.util.List<Message.Held> held) {
        java.util.Map<String, Message.Held> info = new java.util.HashMap<>();
        held.forEach(h -> info.put(h.run(), h));
        java.util.Set<String> judged = unresumed;
        unresumed = java.util.Set.of();
        judged.stream().filter(r -> !still.contains(r)).forEach(r -> {
            RemoteProcess p = runs.remove(r);
            if (p != null) {
                p.lost();
            }
        });
        still.stream().filter(r -> !runs.containsKey(r) && !starts.containsKey(r) && !holding.containsKey(r)).forEach(r -> {
            Message.Held h = info.get(r);
            if (h != null && h.replayable() && wanted(h)) {
                log.info("Worker {} still runs {}, from before a restart: held for its turn to take back", worker, r);
                holding.put(r, new Held(h.company(), HOLDS.schedule(() -> discard(r), HELD_FOR.toMillis(), TimeUnit.MILLISECONDS)));
                return;
            }
            log.info("Worker {} still runs {}, which nothing here waits for (from before a restart): ending it", worker, r);
            sendQuietly(new Message.ProcKill(r));
        });
        resumed.complete(null);
    }

    private boolean wanted(Message.Held h) {
        com.superagent.core.process.RunAdoption a = adoption;
        if (a == null || h.company() == null || h.company().isBlank()) {
            return false;
        }
        try {
            return com.superagent.core.tenant.TenantContext.call(h.company(), () -> a.wanted(h.run()));
        } catch (Exception e) {
            log.warn("Worker {}: whether run {} is wanted back couldn't be told ({}): ending it", worker, h.run(), e.toString());
            return false;
        }
    }

    /**
     * The run under {@code key}, held since a restart, taken back: its output comes again from the start, then on as
     * it runs, and its exit. Null when no such run is held here (it ended unseen, or was never this Worker's).
     */
    RemoteProcess adopt(String key) throws IOException {
        try {
            await(resumed, RESUME_WAIT, "which runs it still has");
        } catch (IOException e) {
            return null; // it never said: nothing is held
        }
        Held h = holding.remove(key);
        if (h == null) {
            return null;
        }
        h.end().cancel(false);
        RemoteProcess p = new RemoteProcess(key, this);
        p.company = h.company();
        p.adopted = true;
        runs.put(key, p);
        try {
            send(new Message.ProcReplay(key, 0));
        } catch (IOException e) {
            runs.remove(key);
            sendQuietly(new Message.ProcKill(key));
            throw e;
        }
        log.info("Worker {}: run {} taken back after the restart", worker, key);
        return p;
    }

    /** Whether a run under {@code key} is held here for its turn to take back (once the Worker said what it has). */
    public boolean holds(String key) {
        try {
            await(resumed, RESUME_WAIT, "which runs it still has");
        } catch (IOException e) {
            return false;
        }
        return holding.containsKey(key);
    }

    /** The control plane is going down: the run under {@code key} goes on there; what waits on it here is let go. */
    public void release(String key) {
        RemoteProcess p = runs.remove(key);
        if (p != null) {
            p.released = true;
            p.lost();
        }
    }

    /** The run under {@code key}, held since a restart, won't be taken back: it's ended. */
    public void discard(String key) {
        Held h = holding.remove(key);
        if (h != null) {
            h.end().cancel(false);
            log.info("Worker {}: run {} from before the restart wasn't taken back: ending it", worker, key);
            sendQuietly(new Message.ProcKill(key));
        }
    }

    /** Gone for good (not back within the grace, revoked): every run's outcome is unknown. */
    @Override
    public void closed() {
        detached();
        held.clear();
        runs.values().forEach(RemoteProcess::lost);
        runs.clear();
    }

    /** Sends the start and waits for its answer; on none in time the run is given up (and killed if it comes late). */
    Message start(RemoteProcess p, Message.ProcStart start) throws IOException {
        try {
            await(resumed, RESUME_WAIT, "which runs it still has");
        } catch (IOException e) {
            // it never said (an older Worker): go on, as before
        }
        CompletableFuture<Message> answer = new CompletableFuture<>();
        starts.put(start.run(), answer);
        p.company = start.spec().company();
        runs.put(start.run(), p);
        try {
            send(start);
            Message m = await(answer, START_ANSWER, "start " + start.run());
            if (m instanceof Message.ProcRejected) {
                runs.remove(start.run());
            }
            return m;
        } catch (IOException | RuntimeException e) {
            starts.remove(start.run());
            runs.remove(start.run());
            throw e;
        }
    }

    Message.WsResult call(Message.WsCall call) throws IOException {
        CompletableFuture<Message.WsResult> answer = new CompletableFuture<>();
        calls.put(call.id(), answer);
        try {
            send(call);
            return await(answer, CALL_ANSWER, call.op() + " " + call.path());
        } finally {
            calls.remove(call.id());
        }
    }

    static String newId() {
        return UUID.randomUUID().toString();
    }

    private <T> T await(CompletableFuture<T> f, Duration limit, String what) throws IOException {
        try {
            return f.get(limit.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            throw new IOException("Worker " + worker + " didn't answer " + what + " within " + limit.toSeconds() + "s");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new java.io.InterruptedIOException("interrupted waiting for Worker " + worker);
        } catch (ExecutionException e) {
            throw e.getCause() instanceof IOException io ? io : new IOException(e.getCause());
        }
    }
}
