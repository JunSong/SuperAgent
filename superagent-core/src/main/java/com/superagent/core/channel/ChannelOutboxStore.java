package com.superagent.core.channel;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/** The outgoing queue: enqueue, claim due rows, record the outcome. */
public interface ChannelOutboxStore {

    /** False when the idempotency key already has a row (the message is already queued). */
    boolean enqueue(ChannelOutboxMessage message);

    /** Rows due at {@code now}, moved to {@code sending} so another worker doesn't take them. */
    List<ChannelOutboxMessage> claimDue(Instant now, int limit);

    void save(ChannelOutboxMessage message);

    List<ChannelOutboxMessage> recent(String owner, int limit);

    /** The current company's most recent rows, newest first. */
    default List<ChannelOutboxMessage> recentAll(int limit) {
        return List.of();
    }

    Optional<ChannelOutboxMessage> find(String id);

    /** The message the channel posted under this id, when it is known: a read / delivery event points back here. */
    default Optional<ChannelOutboxMessage> findByExternal(String channel, String externalId) {
        return Optional.empty();
    }

    /** Drops finished rows older than {@code cutoff} (sent, failed); returns how many. */
    default int deleteBefore(java.time.Instant cutoff) {
        return 0;
    }

    /** The current company's queue backlog: messages still waiting to be sent, and when the oldest was queued. */
    default Backlog backlog() {
        return new Backlog(0, null);
    }

    /** Pending rows for one channel in the current company. */
    default Backlog backlog(String channel) {
        return new Backlog(0, null);
    }

    /** Pending rows in the current company, with the oldest pending row's creation time (null when empty). */
    record Backlog(int pending, Instant oldestCreatedAt) {
    }
}
