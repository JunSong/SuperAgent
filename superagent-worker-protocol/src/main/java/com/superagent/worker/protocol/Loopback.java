package com.superagent.worker.protocol;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Two channels joined in memory, each message going through its JSON text as it would on a wire. Each direction
 * delivers on its own thread, in order, so a receiver that sends from inside {@code receive} doesn't re-enter itself:
 * how a network behaves, for tests and for a Worker in the same process.
 */
public final class Loopback {

    private Loopback() {
    }

    public record Pair(Channel a, Channel b) {
    }

    /** {@code a} sends to {@code toB}'s side and receives with {@code toA}; {@code b} the other way round. */
    public static Pair join(Channel.Receiver toA, Channel.Receiver toB) {
        AtomicBoolean open = new AtomicBoolean(true);
        ExecutorService intoA = Executors.newSingleThreadExecutor(r -> daemon(r, "loopback-a"));
        ExecutorService intoB = Executors.newSingleThreadExecutor(r -> daemon(r, "loopback-b"));
        Runnable close = () -> {
            if (open.compareAndSet(true, false)) {
                intoA.execute(toA::closed);
                intoB.execute(toB::closed);
                intoA.shutdown();
                intoB.shutdown();
            }
        };
        return new Pair(side(open, intoB, toB, close), side(open, intoA, toA, close));
    }

    private static Channel side(AtomicBoolean open, ExecutorService into, Channel.Receiver receiver, Runnable close) {
        return new Channel() {
            @Override
            public void send(Message m) {
                if (!open.get()) {
                    throw new IllegalStateException("channel closed");
                }
                String text = Wire.encode(m);
                into.execute(() -> {
                    Message in = Wire.decode(text);
                    if (in != null) {
                        receiver.receive(in);
                    }
                });
            }

            @Override
            public void close() {
                close.run();
            }
        };
    }

    private static Thread daemon(Runnable r, String name) {
        Thread t = new Thread(r, name);
        t.setDaemon(true);
        return t;
    }
}
