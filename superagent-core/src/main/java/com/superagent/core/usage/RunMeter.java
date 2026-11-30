package com.superagent.core.usage;

import com.superagent.core.chat.AgentEvent;
import com.superagent.core.chat.AgentEventType;
import com.superagent.core.chat.Cancellation;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Watches one run's events for what its usage record should say about it: tools called, how long it took and how it
 * ended. Created when the run starts.
 */
public final class RunMeter {

    public static final String OK = "ok";
    public static final String ERROR = "error";
    public static final String STOPPED = "stopped";

    /** What a run did, as far as its events show. */
    public record Stats(int toolCalls, long durationMs, String outcome) {
        public static final Stats NONE = new Stats(0, 0, null);
    }

    private final long started = System.currentTimeMillis();
    private final Cancellation cancellation;
    private final AtomicInteger toolCalls = new AtomicInteger();
    private final AtomicBoolean failed = new AtomicBoolean();

    /** {@code cancellation}: the run's, so a stopped run says so; null when it can't be stopped. */
    public RunMeter(Cancellation cancellation) {
        this.cancellation = cancellation;
    }

    public void see(AgentEvent event) {
        if (event.type() == AgentEventType.TOOL_USE) {
            toolCalls.incrementAndGet();
        } else if (event.type() == AgentEventType.ERROR) {
            failed.set(true);
        }
    }

    public Stats stats() {
        String outcome = cancellation != null && cancellation.isCancelled() ? STOPPED : failed.get() ? ERROR : OK;
        return new Stats(toolCalls.get(), System.currentTimeMillis() - started, outcome);
    }
}
