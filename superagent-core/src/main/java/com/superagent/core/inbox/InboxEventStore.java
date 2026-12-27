package com.superagent.core.inbox;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

public interface InboxEventStore {

    /** Stores the event unless one with the same source + externalId exists; true when it was new. */
    boolean insertIfAbsent(InboxEvent event);

    void update(InboxEvent event);

    /** The owner's unprocessed events of this priority, oldest first. */
    List<InboxEvent> pending(String owner, EventPriority priority, int limit);

    /** The owner's most recent events, newest first. */
    List<InboxEvent> recent(String owner, int limit);

    /** A project's most recent events, newest first: what the project's own daily summary reads. */
    default List<InboxEvent> recentForProject(String projectId, int limit) {
        return List.of();
    }

    /** The owner's events after a (receivedAt, id) cursor, oldest first: what a processor pulls to take over. */
    List<InboxEvent> deliverable(String owner, Instant after, String afterId, int limit);

    /** A project's events after a (receivedAt, id) cursor, oldest first. */
    List<InboxEvent> deliverableProject(String projectId, Instant after, String afterId, int limit);

    /** Messages received in [from, to), for the audited compliance export; {@code owner} limits it to one person. */
    List<InboxEvent> export(Instant from, Instant to, String owner, int limit);

    /**
     * One page of received messages in [from, to), newest first; {@code owner} limits it to one person. Stores that
     * can count and page in the database override this; the default pages {@link #export} in memory.
     */
    default InboxMessagePage query(InboxMessageQuery q) {
        int size = Math.max(1, Math.min(q.size(), 200));
        int page = Math.max(1, q.page());
        Instant from = q.from() == null ? Instant.EPOCH : q.from();
        Instant to = q.to() == null ? Instant.now() : q.to();
        List<InboxEvent> all = export(from, to, q.owner(), 5000);
        int start = Math.min(all.size(), (page - 1) * size);
        int end = Math.min(all.size(), start + size);
        return new InboxMessagePage(all.subList(start, end), all.size(), page, size);
    }

    Optional<InboxEvent> findEvent(String id);

    /** Every stored copy of one external message (one per recipient), for a recall or an edit to be applied. */
    List<InboxEvent> findByExternal(String source, String externalId);

    /** Drops events received before {@code cutoff}; returns how many. */
    int deleteBefore(Instant cutoff);
}
