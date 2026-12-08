package com.superagent.worker.remote;

import com.superagent.core.process.LaunchedProcess;
import com.superagent.worker.protocol.Message;
import com.superagent.worker.protocol.Wire;

import java.io.InputStream;
import java.io.OutputStream;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

/** A process running on a Worker, as the control plane sees it: the same calls as one on this machine. */
final class RemoteProcess implements LaunchedProcess {

    /** The exit code when the connection went before the process's exit came: the outcome is unknown. */
    static final int LOST = -1;

    private final String run;
    private final WorkerLink link;
    private final ByteQueue out = new ByteQueue(), err = new ByteQueue();
    private final CompletableFuture<Integer> exit = new CompletableFuture<>();
    private final AtomicBoolean stdinClosed = new AtomicBoolean();
    private volatile long pid = -1;
    private long lastSeq;
    private volatile Message.ExitReason reason;
    private volatile java.util.List<com.superagent.core.process.Collect.Collected> collected = java.util.List.of();

    /** The company it runs for; set as it starts. */
    volatile String company;
    /**
     * Taken back after a restart: it was given its input by the control plane that started it, so what is written
     * to it now (the same prompt, written again by the turn taking it back) goes nowhere; closing its input still does.
     */
    volatile boolean adopted;
    /** Let go as the control plane goes down: it runs on, for the next start to take back; nothing here ends it. */
    volatile boolean released;

    RemoteProcess(String run, WorkerLink link) {
        this.run = run;
        this.link = link;
    }

    void accepted(long pid) {
        this.pid = pid;
    }

    /** Output in order; one seen before (sent again after a reconnect) is dropped, and what arrived is acknowledged. */
    void output(Message.ProcOutput m) {
        synchronized (this) {
            // Taken back: only the next in order. Live output that comes before the replay is sent again by it.
            if (m.seq() <= lastSeq || (adopted && m.seq() != lastSeq + 1)) {
                return;
            }
            lastSeq = m.seq();
        }
        (m.stream() == Message.Stream.stdout ? out : err).add(Wire.bytes(m.data()));
        link.sendQuietly(new Message.ProcAck(run, m.seq()));
    }

    /** Taken back and its replay not yet through {@code exit}'s output: the replay sends the exit again after it. */
    synchronized boolean behind(Message.ProcExit exit) {
        return adopted && lastSeq < exit.lastSeq();
    }

    void exit(Message.ProcExit m) {
        reason = m.reason();
        collected = m.collected().stream()
                .map(c -> new com.superagent.core.process.Collect.Collected(c.file(), c.lines())).toList();
        out.end();
        err.end();
        exit.complete(m.code());
    }

    void lost() {
        reason = Message.ExitReason.lost;
        out.end();
        err.end();
        exit.complete(LOST);
    }

    @Override
    public java.util.List<com.superagent.core.process.Collect.Collected> collected() {
        return collected;
    }

    /** Why it ended (null while it runs). */
    Message.ExitReason reason() {
        return reason;
    }

    @Override
    public OutputStream stdin() {
        return new OutputStream() {
            @Override
            public void write(int b) throws java.io.IOException {
                write(new byte[] {(byte) b}, 0, 1);
            }

            @Override
            public void write(byte[] b, int off, int len) throws java.io.IOException {
                if (len > 0 && !stdinClosed.get() && !adopted) {
                    link.send(new Message.ProcStdin(run, Wire.bytes(java.util.Arrays.copyOfRange(b, off, off + len)), false));
                }
            }

            @Override
            public void close() {
                if (stdinClosed.compareAndSet(false, true) && alive()) {
                    try {
                        link.send(new Message.ProcStdin(run, null, true));
                    } catch (java.io.IOException e) {
                        // the Worker is disconnected: its run ends with the grace, or resumes with its input open
                    }
                }
            }
        };
    }

    @Override public InputStream stdout() { return out; }
    @Override public InputStream stderr() { return err; }
    @Override public boolean alive() { return !exit.isDone(); }
    @Override public long pid() { return pid; }

    @Override
    public boolean waitFor(Duration timeout) throws InterruptedException {
        try {
            exit.get(Math.max(0, timeout.toMillis()), TimeUnit.MILLISECONDS);
            return true;
        } catch (TimeoutException e) {
            return false;
        } catch (ExecutionException e) {
            return true;
        }
    }

    @Override
    public int waitFor() throws InterruptedException {
        try {
            return exit.get();
        } catch (ExecutionException e) {
            return LOST;
        }
    }

    @Override
    public int exitCode() {
        if (!exit.isDone()) {
            throw new IllegalThreadStateException("process " + run + " has not exited");
        }
        return exit.join();
    }

    @Override
    public void kill() {
        if (alive() && !released) {
            link.sendQuietly(new Message.ProcKill(run));
        }
    }

    /** Asks for a polite end, forced after {@code grace} on the Worker; waits a little longer for the exit to arrive. */
    @Override
    public void terminate(Duration grace) throws InterruptedException {
        if (alive() && !released) {
            link.sendQuietly(new Message.ProcTerminate(run, grace.toMillis()));
            waitFor(grace.plusSeconds(10));
        }
    }
}
