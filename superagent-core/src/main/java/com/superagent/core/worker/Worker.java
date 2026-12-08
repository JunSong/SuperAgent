package com.superagent.core.worker;

import java.time.Instant;

/**
 * A machine agents' processes and workspaces run on. A shared one is the platform's, not a company's: every company's
 * runs may go there (each in its own directories). It registered once with the platform's registration token and
 * connects since with a credential of its own. {@code info} is what it last said about itself (its CLIs, its
 * workspaces, its system), as JSON; {@code isolation}, {@code capacity} and {@code version} are taken from it.
 */
public record Worker(String id, Kind kind, String name, String isolation, int capacity, State state, String version,
                     String info, Instant lastSeenAt, Instant createdAt, String companyId, String ownerId) {

    /** The platform's (no company, no owner). */
    public Worker(String id, Kind kind, String name, String isolation, int capacity, State state, String version,
                  String info, Instant lastSeenAt, Instant createdAt) {
        this(id, kind, name, isolation, capacity, state, version, info, lastSeenAt, createdAt, null, null);
    }

    /**
     * {@code SHARED}: the platform's, any company's runs may go there. {@code PERSONAL}: an employee's own computer
     * (v0.4 §7), bound to them ({@code companyId}, {@code ownerId}): only their own runs go there.
     */
    public enum Kind { SHARED, PERSONAL }

    public boolean personal() {
        return kind == Kind.PERSONAL;
    }

    /**
     * {@code LOST}: not connected (it went away, or hasn't come back since a restart). {@code DRAINING}: takes no new
     * work, finishes what it has. {@code REVOKED}: its credential no longer connects.
     */
    public enum State { ONLINE, LOST, DRAINING, REVOKED }

    public Worker withState(State s) {
        return new Worker(id, kind, name, isolation, capacity, s, version, info, lastSeenAt, createdAt, companyId, ownerId);
    }
}
