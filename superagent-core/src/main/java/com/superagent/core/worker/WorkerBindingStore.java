package com.superagent.core.worker;

import java.time.Instant;
import java.util.Optional;

/**
 * Binding codes an employee makes on their "My computer" page, for their own computer to register with as a personal
 * Worker (v0.4 §4, §7). Only a code's hash is kept. Like the Workers, not scoped to a company: a Worker connecting has
 * only the code; each code says whose it is.
 */
public interface WorkerBindingStore {

    /** Whose a code is, until when. */
    record Binding(String companyId, String userId, Instant expiresAt) {
    }

    /** A new code of employee {@code userId} in the current company. */
    void add(String codeHash, String userId, Instant expiresAt);

    /** The binding of a code not yet used and not expired at {@code now}. */
    Optional<Binding> find(String codeHash, Instant now);

    /** Uses it up: true for the one caller that does (a code binds one computer). */
    boolean take(String codeHash);
}
