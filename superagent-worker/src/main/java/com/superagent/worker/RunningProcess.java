package com.superagent.worker;

import com.superagent.core.process.LaunchedProcess;
import com.superagent.worker.protocol.Message;
import com.superagent.worker.protocol.Wire;

import java.io.IOException;
import java.io.InputStream;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.function.Consumer;

/**
 * One process a control plane started on this Worker: its output numbered across both streams and kept until
 * acknowledged, its exit sent after all of it, its own timeout kept here. All of its output also goes to a spool file
 * (up to {@link #SPOOL_BYTES}), so that a control plane that restarted while it ran can take it back and have
 * everything it said sent again ({@code proc.replay}).
 */
final class RunningProcess {

    /** What's kept for a control plane that hasn't acknowledged it; beyond this the oldest goes. */
    static final long KEEP_BYTES = 50L * 1024 * 1024;
    /** What's spooled at most; a run that says more can't be replayed in full (its turn starts again instead). */
    static final long SPOOL_BYTES = 256L * 1024 * 1024;

    private final String run;
    private final LaunchedProcess process;
    private final Consumer<Message> out;
    private final Deque<Message.ProcOutput> unacked = new ArrayDeque<>();
    private long seq;
    private long kept;
    private boolean incomplete;
    private volatile Message.ExitReason ending;
    private Message.ProcExit exit;
    private final String company;
    private final java.nio.file.Path spool; // null: none kept
    private java.io.Writer spooled;
    private long spoolBytes;
    private boolean spoolComplete;

    RunningProcess(String run, LaunchedProcess process, Consumer<Message> out) {
        this(run, process, out, null, null);
    }

    /** {@code spool}: the file all its output is kept in until it's forgotten; null keeps none. */
    RunningProcess(String run, LaunchedProcess process, Consumer<Message> out, String company, java.nio.file.Path spool) {
        this.run = run;
        this.process = process;
        this.out = out;
        this.company = company;
        java.io.Writer w = null;
        if (spool != null) {
            try {
                w = java.nio.file.Files.newBufferedWriter(spool, java.nio.charset.StandardCharsets.US_ASCII);
            } catch (IOException e) {
                w = null; // no spool: it can't be taken back after a restart, nothing else changes
            }
        }
        this.spool = w == null ? null : spool;
        this.spooled = w;
        this.spoolComplete = w != null;
    }

    /** For a control plane that restarted: whose run it is and whether all its output can be sent again. */
    synchronized Message.Held held() {
        return new Message.Held(run, company, spoolComplete);
    }

    /** Pumps both outputs, then reports the exit; ends it at {@code timeout} (null: none). */
    void start(Duration timeout) {
        Thread stdout = pump(process.stdout(), Message.Stream.stdout);
        Thread stderr = pump(process.stderr(), Message.Stream.stderr);
        Thread.ofVirtual().name("worker-exit-" + run).start(() -> finish(stdout, stderr, timeout));
    }

    private Thread pump(InputStream in, Message.Stream stream) {
        return Thread.ofVirtual().name("worker-" + stream + "-" + run).start(() -> {
            byte[] buf = new byte[8192];
            try (in) {
                int n;
                while ((n = in.read(buf)) > 0) {
                    emit(stream, java.util.Arrays.copyOf(buf, n));
                }
            } catch (IOException e) {
                // the process ended under it: what was read went out
            }
        });
    }

    private synchronized void emit(Message.Stream stream, byte[] data) {
        Message.ProcOutput m = new Message.ProcOutput(run, stream, ++seq, Wire.bytes(data));
        spool(m);
        unacked.addLast(m);
        kept += data.length;
        while (kept > KEEP_BYTES && unacked.size() > 1) {
            kept -= Wire.bytes(unacked.removeFirst().data()).length;
            incomplete = true;
        }
        out.accept(m);
    }

    private void finish(Thread stdout, Thread stderr, Duration timeout) {
        try {
            if (timeout != null && !process.waitFor(timeout)) {
                ending = Message.ExitReason.timeout;
                process.kill();
            }
            int code = process.waitFor();
            stdout.join();
            stderr.join();
            Message.ExitReason reason = ending != null ? ending : Message.ExitReason.exited;
            synchronized (this) {
                closeSpool(); // written in full: it stays readable for a replay until it's forgotten
                exit = new Message.ProcExit(run, code, reason, seq, incomplete, process.collected().stream()
                        .map(c -> new Message.Collected(c.file(), c.lines())).toList());
                out.accept(exit);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** One line per output: seq, stream, base64 data. Past the cap it stops: replay would be incomplete. */
    private void spool(Message.ProcOutput m) {
        if (spooled == null) {
            return;
        }
        String line = m.seq() + " " + m.stream() + " " + m.data() + "\n";
        try {
            if (spoolBytes + line.length() > SPOOL_BYTES) {
                throw new IOException("past " + SPOOL_BYTES + " bytes");
            }
            spooled.write(line);
            spoolBytes += line.length();
        } catch (IOException e) {
            spoolComplete = false;
            closeSpool();
        }
    }

    private void closeSpool() {
        try {
            if (spooled != null) {
                spooled.close();
            }
        } catch (IOException e) {
            // nothing more to keep
        }
        spooled = null;
    }

    /**
     * Sends its output after {@code fromSeq} again from the spool, then its exit if it ended; output that comes later
     * follows as usual. Nothing (and its exit) when the spool isn't whole: a control plane only asks when it was.
     */
    synchronized void replay(long fromSeq, Consumer<Message> to) {
        if (!spoolComplete || spool == null) {
            return;
        }
        try {
            if (spooled != null) {
                spooled.flush();
            }
            try (java.io.BufferedReader in = java.nio.file.Files.newBufferedReader(spool, java.nio.charset.StandardCharsets.US_ASCII)) {
                String line;
                while ((line = in.readLine()) != null) {
                    String[] f = line.split(" ", 3);
                    long s = Long.parseLong(f[0]);
                    if (s > fromSeq) {
                        to.accept(new Message.ProcOutput(run, Message.Stream.valueOf(f[1]), s, f.length > 2 ? f[2] : ""));
                    }
                }
            }
        } catch (IOException | RuntimeException e) {
            return; // the control plane waits for its exit in vain and ends it: the turn starts again
        }
        if (exit != null) {
            to.accept(exit);
        }
    }

    /** Forgotten: its spool goes. */
    synchronized void forget() {
        closeSpool();
        if (spool != null) {
            try {
                java.nio.file.Files.deleteIfExists(spool);
            } catch (IOException e) {
                // removed with the next start's sweep
            }
        }
    }

    /** What wasn't acknowledged, in order, and its exit if it ended: for a control plane that's back. */
    synchronized void resend(Consumer<Message> to) {
        unacked.forEach(to);
        if (exit != null) {
            to.accept(exit);
        }
    }

    synchronized void ack(long upTo) {
        while (!unacked.isEmpty() && unacked.peekFirst().seq() <= upTo) {
            kept -= Wire.bytes(unacked.removeFirst().data()).length;
        }
    }

    private volatile byte[] filesMcp; // the run's file MCP address, in place of the placeholder in its stdin; null: none

    /** Its stdin gets {@code address} in place of {@code ${files-mcp}} (protocol 1.13). */
    void fillFilesMcp(String address) {
        this.filesMcp = address == null ? null : address.getBytes(java.nio.charset.StandardCharsets.UTF_8);
    }

    void stdin(Message.ProcStdin m) throws IOException {
        if (m.data() != null) {
            byte[] data = Wire.bytes(m.data());
            process.stdin().write(filesMcp == null ? data : replaced(data, PLACEHOLDER, filesMcp));
            process.stdin().flush();
        }
        if (m.close()) {
            process.stdin().close();
        }
    }

    private static final byte[] PLACEHOLDER = com.superagent.core.process.Placeholders.FILES_MCP
            .getBytes(java.nio.charset.StandardCharsets.UTF_8);

    static byte[] replaced(byte[] in, byte[] what, byte[] with) {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream(in.length);
        int i = 0;
        outer:
        while (i < in.length) {
            if (i + what.length <= in.length) {
                for (int j = 0; j < what.length; j++) {
                    if (in[i + j] != what[j]) {
                        out.write(in[i++]);
                        continue outer;
                    }
                }
                out.write(with, 0, with.length);
                i += what.length;
            } else {
                out.write(in[i++]);
            }
        }
        return out.toByteArray();
    }

    void kill() {
        ending = Message.ExitReason.killed;
        process.kill();
    }

    void terminate(long graceMillis) {
        ending = Message.ExitReason.killed;
        Thread.ofVirtual().start(() -> {
            try {
                process.terminate(Duration.ofMillis(graceMillis));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
    }
}
