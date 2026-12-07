package com.superagent.worker.protocol;

/**
 * One side of a connection between the control plane and a Worker: messages go out in the order sent, and come in, in
 * the order the other side sent them, to the receiver given when it was made. WebSocket carries it in production; what
 * runs over it doesn't know which carrier it is.
 */
public interface Channel extends AutoCloseable {

    void send(Message m);

    @Override
    void close();

    /** Where a side's incoming messages go, one at a time, in order. */
    @FunctionalInterface
    interface Receiver {
        void receive(Message m);

        /** The connection ended (closed by either side, or lost). */
        default void closed() {
        }
    }
}
