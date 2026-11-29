package com.superagent.core.usage;

import com.superagent.core.chat.AgentEvent;
import com.superagent.core.chat.AgentEventSink;
import com.superagent.core.chat.AgentEventType;

/**
 * Keeps every model run's token usage, on the person it was for. Whoever runs a model passes its event sink through
 * {@link #tap}: the TOKENS events go here, never on to the run's output. Every attempt counts (a retry on another key
 * is billed too).
 */
public interface UsageRecorder {

    /** {@code tokensJson}: a TOKENS event's payload. Returns its estimated cost in USD, null when no price is known. */
    Double record(UsageContext context, String tokensJson);

    /** As {@link #record(UsageContext, String)}, with what the run did besides (tools called, time, how it ended). */
    default Double record(UsageContext context, String tokensJson, RunMeter.Stats stats) {
        return record(context, tokensJson);
    }

    /**
     * A call priced by something other than tokens (minutes of audio transcribed, say): kept as a record with no tokens
     * and this cost, so it shows on the person, the task and the usage page like any other.
     */
    default void recordCost(UsageContext context, String model, double usd) {
    }

    /** {@code sink} with the TOKENS events taken out and recorded ({@code recorder} null: just taken out). */
    static AgentEventSink tap(UsageRecorder recorder, UsageContext context, AgentEventSink sink) {
        return tap(recorder, context, sink, null);
    }

    /** As above, also keeping what the run did; {@code cancellation} (may be null) tells a stopped run. */
    static AgentEventSink tap(UsageRecorder recorder, UsageContext context, AgentEventSink sink,
                              com.superagent.core.chat.Cancellation cancellation) {
        RunMeter meter = new RunMeter(cancellation);
        return event -> {
            if (event.type() == AgentEventType.TOKENS) {
                if (recorder != null && context != null) {
                    recorder.record(context, event.payload(), meter.stats());
                }
                return;
            }
            meter.see(event);
            sink.emit(event);
        };
    }

    /** The event a runner emits at the end of a run. */
    static AgentEvent event(String sessionId, long seq, String tokensJson) {
        return new AgentEvent(sessionId, null, seq, AgentEventType.TOKENS, tokensJson, java.time.Instant.now());
    }
}
