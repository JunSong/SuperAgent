package com.superagent.core.worker;

import java.time.Instant;
import java.util.Optional;

/**
 * Each employee's preferred Worker, per where their runs go (v0.4 §5): the one their last run went to, where its CLI's
 * conversations still are. Only to make use of those; a run may always go elsewhere. Scoped to the current company.
 */
public interface WorkerPreferenceStore {

    /** Where runs go: the platform's Workers. */
    String CLOUD = "cloud";
    /** Where runs go: the employee's own computer (a personal Worker of theirs). */
    String MY_COMPUTER = "my_computer";

    Optional<String> find(String userId, String runOn);

    /** {@code workerId} is their preferred one now, last used {@code at}. */
    void save(String userId, String runOn, String workerId, Instant at);
}
