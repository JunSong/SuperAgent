package com.superagent.task;

import com.superagent.core.chat.AgentEvent;
import com.superagent.core.chat.AgentEventType;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;

/** A turn that goes quiet is said so in the run log; it is never interrupted. */
class StalledTurnTest {

    @Test
    void aSilentTurnIsSaidInTheRunLogWithoutBeingInterrupted() throws Exception {
        List<AgentEvent> events = new CopyOnWriteArrayList<>();
        StalledTurn stall = new StalledTurn(events::add, "task-1", "msg-1", 80, 80);
        try {
            waitFor(() -> !events.isEmpty(), 2000);
            assertThat(events).isNotEmpty();
            assertThat(events.get(0).type()).isEqualTo(AgentEventType.SYSTEM);
            assertThat(events.get(0).payload()).contains("没有收到任何输出", "先不打断");
        } finally {
            stall.close();
        }
        int after = events.size();
        Thread.sleep(200);
        assertThat(events).hasSize(after); // closed: nothing more is said
    }

    @Test
    void outputFromTheCliStartsTheSilenceOver() throws Exception {
        List<AgentEvent> events = new CopyOnWriteArrayList<>();
        StalledTurn stall = new StalledTurn(events::add, "task-1", "msg-1", 120, 120);
        try {
            stall.emit(new AgentEvent("s", null, 1, AgentEventType.TEXT, "hi", Instant.now()));
            Thread.sleep(60);
            assertThat(events).extracting(AgentEvent::type).containsExactly(AgentEventType.TEXT); // not quiet long enough yet
        } finally {
            stall.close();
        }
    }

    private static void waitFor(java.util.function.BooleanSupplier condition, long millis) throws InterruptedException {
        long deadline = System.currentTimeMillis() + millis;
        while (System.currentTimeMillis() < deadline && !condition.getAsBoolean()) {
            Thread.sleep(20);
        }
    }
}
