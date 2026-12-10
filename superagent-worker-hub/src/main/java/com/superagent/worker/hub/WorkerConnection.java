package com.superagent.worker.hub;

import com.superagent.core.worker.Worker;
import com.superagent.worker.protocol.Channel;
import com.superagent.worker.protocol.Message;
import com.superagent.worker.protocol.Wire;
import com.superagent.worker.remote.WorkerLink;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * One Worker's connection, whatever carries it: its first message must register it (the protocol's major version must
 * match), then its heartbeats keep it online and everything else goes to its {@link WorkerLink}. Who it is was settled
 * before this started, by what it connected with: its credential, or the registration token (a new Worker, given its
 * id and credential on registering).
 */
public final class WorkerConnection implements Channel.Receiver {

    private static final Logger log = LoggerFactory.getLogger(WorkerConnection.class);

    private final WorkerService.Caller caller;
    private final WorkerService service;
    private final WorkerRegistry registry;
    private final WorkerUpdates updates;
    private volatile Worker worker;
    private volatile WorkerLink link;
    private volatile Channel channel;
    private volatile Instant lastHeard = Instant.now();
    private volatile int running;
    private volatile Message.Heartbeat lastBeat;

    public WorkerConnection(WorkerService.Caller caller, WorkerService service, WorkerRegistry registry) {
        this(caller, service, registry, null);
    }

    /** {@code updates}: offers a Worker running another program this one; null offers none. */
    public WorkerConnection(WorkerService.Caller caller, WorkerService service, WorkerRegistry registry,
                            WorkerUpdates updates) {
        this.caller = caller;
        this.service = service;
        this.registry = registry;
        this.updates = updates;
        this.worker = caller.known();
        this.seenBefore = caller.known() == null ? null : caller.known().lastSeenAt();
    }

    /** When it was last seen before this connection; null for one registering now. */
    private final Instant seenBefore;

    /** The channel its answers go out on; set before the first message comes in. */
    public void attach(Channel channel) {
        this.channel = channel;
    }

    String workerId() {
        Worker w = worker;
        return w == null ? "(registering)" : w.id();
    }

    WorkerLink link() {
        return link;
    }

    Instant lastHeard() {
        return lastHeard;
    }

    /** Its processes as of its last heartbeat. */
    int running() {
        return running;
    }

    /** Its last heartbeat; null before the first. */
    Message.Heartbeat lastBeat() {
        return lastBeat;
    }

    @Override
    public void receive(Message m) {
        lastHeard = Instant.now();
        if (link == null) {
            register(m);
            return;
        }
        if (m instanceof Message.Heartbeat h) {
            running = h.running();
            lastBeat = h;
            service.seen(workerId());
        } else {
            link.receive(m);
        }
    }

    private void register(Message m) {
        if (!(m instanceof Message.Register r)) {
            refuse(Message.ErrorCode.invalid, "the first message must be register");
            return;
        }
        if (r.major() != Wire.MAJOR) {
            refuse(Message.ErrorCode.unsupported_version,
                    "this control plane speaks " + Wire.MAJOR + ".x, not " + r.major() + "." + r.minor());
            return;
        }
        Map<String, Object> info = info(r);
        String protocol = r.major() + "." + r.minor();
        String version = info.get(WorkerService.VERSION) instanceof String v && !v.isBlank() ? v : null;
        java.util.Optional<String> tooOld = service.tooOld(version);
        if (tooOld.isPresent()) {
            if (!caller.registering()) {
                service.refused(worker, r.worker(), info, version, tooOld.get());
            }
            refuse(Message.ErrorCode.unsupported_version, tooOld.get());
            return;
        }
        String credential = null;
        if (caller.registering()) {
            if (!service.claim(caller)) {
                refuse(Message.ErrorCode.revoked, "this binding code was used already: make a new one on the My computer page");
                return;
            }
            WorkerService.Registered created = service.register(r.worker(), info, version, caller);
            worker = created.worker();
            credential = created.credential();
        } else {
            worker = service.registered(worker, r.worker(), info, version);
        }
        // Only now: a Worker that isn't registered sends and is sent nothing else. The link may be one its runs wait on.
        WorkerLink l = registry.linkFor(workerId());
        l.attach(channel);
        link = l; // before answering: what it sends once registered goes to the link
        // Online before answering: whatever follows the answer (work for it, drain / resume) finds it connected.
        registry.attach(this);
        try {
            channel.send(new Message.Registered(Wire.MAJOR, Wire.MINOR, WorkerRegistry.HEARTBEAT_SECONDS,
                    WorkerRegistry.GRACE_SECONDS, workerId(), credential));
            if (updates != null) {
                updates.offerFor(workerId(), info).ifPresent(channel::send);
            }
        } catch (RuntimeException closedMeanwhile) {
            // Revoked, replaced or turned away between going online and the answer: there's no one to answer.
            registry.detach(this);
            log.info("Worker {} went away while registering: {}", workerId(), closedMeanwhile.toString());
            return;
        }
        if (seenBefore != null) {
            registry.returned(l, seenBefore);
        }
        log.info("Worker {} ({}) online{}: protocol {}", workerId(), r.worker(), credential != null ? ", registered now" : "",
                protocol);
    }

    /** What the Worker reported, with the protocol it speaks ({@code protocol}: "1.6"): what may be asked of it. */
    private static Map<String, Object> info(Message.Register r) {
        Map<String, Object> info = new LinkedHashMap<>(r.info() == null ? Map.of() : r.info());
        info.put(WorkspacePlacement.PROTOCOL, r.major() + "." + r.minor());
        return info;
    }

    /** Revoked: told so (it ends its runs and stops connecting), then closed. */
    void revoked() {
        refuse(Message.ErrorCode.revoked, worker != null && worker.personal()
                ? "this computer was removed (by its owner, an admin, or as its owner left)"
                : "this Worker was revoked by the platform operator");
    }

    private void refuse(Message.ErrorCode code, String why) {
        log.warn("Worker {} refused: {}", workerId(), why);
        channel.send(new Message.Refused(new Message.ErrorBody(code, why, false)));
        close();
    }

    @Override
    public void closed() {
        if (link != null) {
            registry.detach(this); // what runs on it waits for it to come back, within the grace
            if (registry.link(workerId()).isEmpty()) {
                service.lost(workerId());
            }
        }
        log.info("Worker {} offline", workerId());
    }

    void close() {
        Channel c = channel;
        if (c != null) {
            c.close();
        }
    }
}
