package com.superagent.core.timing;

/**
 * How long handing a process to its machine took (v0.4 §13: within one data center, under 100 ms), told to the turn
 * being clocked on this thread: its attempt runs the CLI here, and the start goes out from here.
 */
public final class Dispatch {

    private static final ThreadLocal<TurnTimer> TIMER = new ThreadLocal<>();

    private Dispatch() {
    }

    static void watch(TurnTimer timer) {
        TIMER.set(timer);
    }

    static void unwatch(TurnTimer timer) {
        if (TIMER.get() == timer) {
            TIMER.remove();
        }
    }

    /** A start reached its machine and was answered in {@code ms}. */
    public static void took(long ms) {
        TurnTimer timer = TIMER.get();
        if (timer != null) {
            timer.dispatched(ms);
        }
    }
}
