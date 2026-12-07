package com.superagent.core.worker;

import java.time.Instant;
import java.util.List;

/**
 * The employees who left the current company, and when: what a Worker away at the time is told when it's back
 * (v0.4 §6 {@code user.drop}).
 */
public interface EmployeeDropStore {

    void add(String userId, Instant at);

    /** Those who left at {@code from} or later. */
    List<String> since(Instant from);
}
