package com.superagent.core.process;

import java.io.InputStream;
import java.io.OutputStream;
import java.time.Duration;

/** A started process, as callers use one: its streams, its end, and stopping it with everything it started. */
public interface LaunchedProcess {

    OutputStream stdin();

    InputStream stdout();

    /** Empty when the spec merged or discarded it. */
    InputStream stderr();

    /** Whether it ended within {@code timeout}. */
    boolean waitFor(Duration timeout) throws InterruptedException;

    /** Waits for it to end. */
    int waitFor() throws InterruptedException;

    /** Only once it has ended. */
    int exitCode();

    boolean alive();

    /** Asks it and what it started to end; forces whatever is left after {@code grace}. */
    void terminate(java.time.Duration grace) throws InterruptedException;

    /** Ends it now, together with every process it started. */
    void kill();

    /** Once it has ended: what its spec's {@link LaunchSpec#collect()} found; empty when it asked for nothing. */
    default java.util.List<Collect.Collected> collected() {
        return java.util.List.of();
    }

    /** For logs only; -1 when not known. */
    long pid();
}
