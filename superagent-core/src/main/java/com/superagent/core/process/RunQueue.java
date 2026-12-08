package com.superagent.core.process;

import java.time.Duration;
import java.util.function.Supplier;

/**
 * How long a run started on this thread may wait for room on a full Worker (v0.4 §5): a conversation's turn waits a
 * minute at most, then the person is told the machines are busy; anything else (a task, the platform's own calls)
 * waits until there's room, since it queues anyway.
 */
public final class RunQueue {

    /** How long a conversation's turn waits for room. */
    public static final Duration CHAT = Duration.ofSeconds(60);

    private static final ThreadLocal<Duration> WAIT = new ThreadLocal<>();

    private RunQueue() {
    }

    /** {@code work}, its runs waiting at most {@code wait} for room. */
    public static <T> T within(Duration wait, Supplier<T> work) {
        Duration before = WAIT.get();
        WAIT.set(wait);
        try {
            return work.get();
        } finally {
            if (before == null) {
                WAIT.remove();
            } else {
                WAIT.set(before);
            }
        }
    }

    public static void within(Duration wait, Runnable work) {
        within(wait, () -> {
            work.run();
            return null;
        });
    }

    /** How long a run started now may wait; null: until there's room. */
    public static Duration current() {
        return WAIT.get();
    }
}
