package com.superagent.worker;

import com.superagent.worker.protocol.Channel;
import com.superagent.worker.protocol.Message;
import com.superagent.worker.protocol.Wire;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * The Worker's connection to its control plane, which it opens (so a machine behind NAT works): it registers, beats,
 * hands every request to a {@link WorkerSession}, and connects again after a drop, waiting longer each time it fails.
 * One session lives as long as the Worker: after a drop its runs go on for the grace the control plane gave, and a
 * connection back within it resumes them.
 */
public final class WorkerClient implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(WorkerClient.class);

    private final URI server;
    private final WorkerCredential credential;
    private final Message.Register register;
    private final WorkerSession session;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "worker-client");
        t.setDaemon(true);
        return t;
    });
    private volatile boolean closed;
    private volatile CountDownLatch registered = new CountDownLatch(1);
    private volatile WebSocket socket;
    private volatile java.util.function.Consumer<Message.Update> onUpdate = update -> { };

    /** Who takes an {@link Message.Update} the control plane offers; by default nobody (it is ignored). */
    public void onUpdate(java.util.function.Consumer<Message.Update> taker) {
        this.onUpdate = taker;
    }
    private int failures;

    public WorkerClient(URI server, WorkerCredential credential, String name, List<String> labels, Map<String, Object> info,
                        Supplier<WorkerSession> sessions) {
        this.server = server;
        this.credential = credential;
        this.register = new Message.Register(name, Wire.MAJOR, Wire.MINOR, labels, info);
        this.session = sessions.get();
    }

    public void start() {
        timer.execute(this::connect);
    }

    /** Whether it stopped for good: closed, revoked, or its credential is no longer accepted. */
    public boolean stopped() {
        return closed;
    }

    /** Whether it's registered within {@code limit} (for tests and the first start's log). */
    public boolean awaitRegistered(Duration limit) throws InterruptedException {
        return registered.await(limit.toMillis(), TimeUnit.MILLISECONDS);
    }

    private void connect() {
        if (closed) {
            return;
        }
        Connection c = new Connection(session);
        http.newWebSocketBuilder().header("Authorization", "Bearer " + credential.current()).buildAsync(server, c)
                .whenComplete((ws, e) -> {
                    if (e != null && rejected(e)) {
                        stop("its credential (or registration token) is not accepted: revoked, replaced or wrong");
                    } else if (e != null) {
                        log.warn("could not connect to {}: {}", server, e.getMessage());
                        retry();
                    }
                });
    }

    /** The control plane answered the upgrade with 401 / 403: trying again won't change that. */
    static boolean rejected(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof java.net.http.WebSocketHandshakeException h) {
                int status = h.getResponse().statusCode();
                return status == 401 || status == 403;
            }
        }
        return false;
    }

    /** For good: its runs end now and it connects no more; it has to be registered again (the process stays up). */
    private void stop(String why) {
        log.error("{}: its runs end now and it stops connecting to {}; register it again to use it", why, server);
        closed = true;
        session.expire();
    }

    private void retry() {
        if (closed) {
            return;
        }
        long wait = Math.min(60, 1L << Math.min(failures++, 6)); // 1, 2, 4 … 60 s
        timer.schedule(this::connect, wait, TimeUnit.SECONDS);
    }

    @Override
    public void close() {
        closed = true;
        WebSocket ws = socket;
        if (ws != null) {
            ws.sendClose(WebSocket.NORMAL_CLOSURE, "worker stopping");
        }
        timer.shutdownNow();
        session.expire();
    }

    /** One connection: its socket, its session, its heartbeat. */
    private final class Connection implements WebSocket.Listener {
        private final WorkerSession session;
        private final StringBuilder text = new StringBuilder();
        private volatile WebSocket ws;
        private volatile ScheduledFuture<?> beat;
        private volatile boolean ended;

        Connection(WorkerSession session) {
            this.session = session;
        }

        @Override
        public void onOpen(WebSocket ws) {
            this.ws = ws;
            socket = ws;
            session.attach(channel());
            send(register);
            ws.request(1);
        }

        @Override
        public CompletionStage<?> onText(WebSocket ws, CharSequence data, boolean last) {
            text.append(data);
            if (last) {
                Message m = Wire.decode(text.toString());
                text.setLength(0);
                handle(m);
            }
            ws.request(1);
            return null;
        }

        private void handle(Message m) {
            switch (m) {
                case null -> { } // a kind this version doesn't know
                case Message.Registered r -> {
                    if (r.credential() != null && !keep(r)) {
                        return;
                    }
                    failures = 0;
                    long every = Math.max(1, r.heartbeatSeconds());
                    beat = timer.scheduleAtFixedRate(() -> send(MachineReport.heartbeat(session.running(), register.info() == null ? null : register.info().get("workspaces"), session.idle())), every, every,
                            TimeUnit.SECONDS);
                    session.grace(Duration.ofSeconds(r.graceSeconds()));
                    session.resume(); // what ran through a drop, and what it said meanwhile
                    registered.countDown();
                    log.info("registered with {} (protocol {}.{})", server, r.major(), r.minor());
                }
                case Message.Refused r -> {
                    log.error("refused by {}: {}", server, r.error().message());
                    if (r.error().code() == Message.ErrorCode.revoked) {
                        stop("this Worker was revoked");
                    }
                }
                case Message.Update u -> onUpdate.accept(u);
                default -> session.receive(m);
            }
        }

        /** Registered for the first time: its own credential, kept before anything else is done. */
        private boolean keep(Message.Registered r) {
            try {
                credential.replace(r.credential());
                log.info("registered as Worker {}: its credential is kept and used from now on", r.workerId());
                return true;
            } catch (java.io.IOException e) {
                log.error("could not keep the credential it was given ({}): stopping, register it again", e.getMessage());
                closed = true; // connecting again with the registration token would register another Worker
                ws.abort();
                return false;
            }
        }

        @Override
        public CompletionStage<?> onClose(WebSocket ws, int status, String reason) {
            ended(status + " " + reason);
            return null;
        }

        @Override
        public void onError(WebSocket ws, Throwable error) {
            ended(error.getMessage());
        }

        private synchronized void ended(String why) {
            if (ended) {
                return;
            }
            ended = true;
            if (beat != null) {
                beat.cancel(false);
            }
            registered = new CountDownLatch(1);
            log.warn("connection to {} ended: {}", server, why);
            session.closed();
            retry();
        }

        private synchronized void send(Message m) {
            if (ended) {
                return;
            }
            try {
                ws.sendText(Wire.encode(m), true).join(); // one at a time: the socket takes no second send before the first ends
            } catch (java.util.concurrent.CompletionException e) {
                log.debug("not sent, the connection is going: {}", e.getMessage()); // what ran on it ends as lost
            }
        }

        private Channel channel() {
            return new Channel() {
                @Override
                public void send(Message m) {
                    Connection.this.send(m);
                }

                @Override
                public void close() {
                    ws.sendClose(WebSocket.NORMAL_CLOSURE, "");
                }
            };
        }
    }

    /** {@code server} as the connect address: an http(s) base gets the endpoint's path and the ws(s) scheme. */
    static URI endpoint(String server) {
        String s = server.strip().replaceAll("/+$", "");
        if (s.startsWith("http://")) {
            s = "ws://" + s.substring(7);
        } else if (s.startsWith("https://")) {
            s = "wss://" + s.substring(8);
        }
        URI u = URI.create(s);
        boolean local = "localhost".equals(u.getHost()) || "127.0.0.1".equals(u.getHost()) || "::1".equals(u.getHost());
        if (!"wss".equals(u.getScheme()) && !("ws".equals(u.getScheme()) && local)) {
            throw new IllegalArgumentException("a Worker connects over https (wss), except to this machine: " + server);
        }
        return u.getPath() == null || u.getPath().isEmpty() ? URI.create(s + "/api/v1/workers/connect") : u;
    }
}
