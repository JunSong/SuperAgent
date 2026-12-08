package com.superagent.worker.remote;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayDeque;
import java.util.Deque;

/** An input stream fed from another thread: a process's output as its messages arrive, ended once it has all of it. */
final class ByteQueue extends InputStream {

    private final Deque<byte[]> chunks = new ArrayDeque<>();
    private byte[] current = new byte[0];
    private int at;
    private boolean ended;

    synchronized void add(byte[] data) {
        if (data.length > 0 && !ended) {
            chunks.addLast(data);
            notifyAll();
        }
    }

    /** No more is coming: a reader gets what's left, then the end. */
    synchronized void end() {
        ended = true;
        notifyAll();
    }

    @Override
    public synchronized int read() throws IOException {
        byte[] one = new byte[1];
        return read(one, 0, 1) < 0 ? -1 : one[0] & 0xff;
    }

    @Override
    public synchronized int read(byte[] b, int off, int len) throws IOException {
        if (len == 0) {
            return 0;
        }
        while (at == current.length) {
            if (!chunks.isEmpty()) {
                current = chunks.removeFirst();
                at = 0;
            } else if (ended) {
                return -1;
            } else {
                try {
                    wait();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new java.io.InterruptedIOException("interrupted reading a Worker's output");
                }
            }
        }
        int n = Math.min(len, current.length - at);
        System.arraycopy(current, at, b, off, n);
        at += n;
        return n;
    }

    @Override
    public synchronized int available() {
        return current.length - at + chunks.stream().mapToInt(c -> c.length).sum();
    }

    @Override
    public synchronized void close() {
        chunks.clear();
        current = new byte[0];
        at = 0;
        ended = true;
        notifyAll();
    }
}
