package com.superagent.task;

import com.superagent.core.chat.AgentEvent;
import com.superagent.core.chat.AgentEventSink;
import com.superagent.core.chat.AgentEventType;

import java.time.Instant;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * While a turn runs, says so in the task's run log when the CLI has been silent for a while: a slow model, a long
 * command or a network gap all look like a hang from outside.
 *
 * <p>It never interrupts the turn. Waiting costs nothing, and switching conversations or models would throw away the
 * context — a stall usually ends by itself.
 */
final class StalledTurn {

    /** Three minutes: a running CLI normally says something (a thought, a tool call) far more often. */
    static final long WARN_MILLIS = 180_000;
    /** A reminder at most every five minutes, so one long stall isn't repeated over and over. */
    static final long AGAIN_MILLIS = 300_000;

    private static final ScheduledExecutorService TIMER = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "turn-stall");
        t.setDaemon(true);
        return t;
    });

    private final AgentEventSink sink;
    private final String taskId;
    private final String messageId;
    private final long warnMillis;
    private final long againMillis;
    private final ScheduledFuture<?> tick;
    private volatile long lastEventAt = System.currentTimeMillis();
    private volatile long lastNoteAt;
    private volatile boolean closed;

    StalledTurn(AgentEventSink sink, String taskId, String messageId) {
        this(sink, taskId, messageId, WARN_MILLIS, AGAIN_MILLIS);
    }

    /** The shorter intervals are for tests. */
    StalledTurn(AgentEventSink sink, String taskId, String messageId, long warnMillis, long againMillis) {
        this.sink = sink;
        this.taskId = taskId;
        this.messageId = messageId;
        this.warnMillis = warnMillis;
        this.againMillis = againMillis;
        long every = Math.max(50, Math.min(warnMillis, againMillis));
        this.tick = TIMER.scheduleWithFixedDelay(this::check, warnMillis, every, TimeUnit.MILLISECONDS);
    }

    /** The sink a turn should use: every event it sees counts as output. */
    void emit(AgentEvent event) {
        lastEventAt = System.currentTimeMillis();
        sink.emit(event);
    }

    private void check() {
        if (closed) {
            return;
        }
        long now = System.currentTimeMillis();
        long idle = now - lastEventAt;
        if (idle < warnMillis || now - lastNoteAt < againMillis) {
            return;
        }
        lastNoteAt = now;
        long minutes = Math.max(1, TimeUnit.MILLISECONDS.toMinutes(idle));
        sink.emit(new AgentEvent(taskId, messageId, Long.MAX_VALUE, AgentEventType.SYSTEM,
                "已经 " + minutes + " 分钟没有收到任何输出：可能在等模型响应，或正在跑一条很长的命令。先不打断，继续等。",
                Instant.now()));
    }

    /** The turn is over: nothing more to say about it. */
    void close() {
        closed = true;
        tick.cancel(false);
    }
}
