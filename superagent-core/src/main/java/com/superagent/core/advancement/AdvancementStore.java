package com.superagent.core.advancement;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/** Persistence SPI for advancement: where each work item stands, and the log of what was done; per current company. */
public interface AdvancementStore {

    Optional<WorkItem> find(WorkItemType type, String refId);

    void save(WorkItem item);

    /**
     * Takes the item for {@code until}, if no one holds it now; false when another advancer does. The item must have
     * been saved first.
     */
    boolean claim(WorkItemType type, String refId, Instant now, Instant until);

    void release(WorkItemType type, String refId);

    void log(AdvancementRun run);

    /** Newest first; {@code owner} null = everyone in the company. */
    List<AdvancementRun> runs(String owner, int limit);

    /** How many times advancement acted for {@code owner} since {@code since} (escalations and waits not counted). */
    int actedSince(String owner, Instant since);
}
