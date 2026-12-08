package com.superagent.plugin.coding;

import com.superagent.core.workspace.WorkspaceRef;

import java.nio.file.Path;

/**
 * A coding task's paths name their machine: this server's are plain, a Worker's are {@code worker:<id>:/path} (see
 * {@link WorkspaceRef#of}). Git and every file call route by that; these are the few conversions around it.
 */
final class Machines {

    private Machines() {
    }

    private static final java.util.regex.Pattern DRIVE = java.util.regex.Pattern.compile("[A-Za-z]:[/\\\\].*",
            java.util.regex.Pattern.DOTALL);

    /**
     * A Windows path ({@code C:\work} or {@code C:/work}) in forward slashes, as git on Windows prints it: this server
     * may be Linux, whose {@link Path} splits on {@code /} only. Any other path as it is.
     */
    static String slashes(String path) {
        return path != null && DRIVE.matcher(path).matches() ? path.replace('\\', '/') : path;
    }

    /** Absolute on the machine that wrote it, whatever this server runs on: {@code /…} or a Windows drive path. */
    static boolean absolute(String path) {
        return path != null && (path.startsWith("/") || DRIVE.matcher(path).matches()
                || Path.of(path).isAbsolute());
    }

    /** {@code p} is on a Windows machine (its root is a drive). */
    static boolean windows(Path p) {
        return DRIVE.matcher(abs(p)).matches();
    }

    /** {@code path} on {@code worker}'s machine (null: this server). */
    static Path on(String worker, String path) {
        return worker == null ? Path.of(path) : Path.of(new WorkspaceRef(worker, slashes(path)).text());
    }

    /** The whole of the machine {@code p} is on: for the platform's own look at it (where a repository really is). */
    static WorkspaceRef machineOf(Path p) {
        return WorkspaceRef.machine(WorkspaceRef.of(p.toString()).worker());
    }

    /** {@code p} as its own machine names it (for a call on {@link #machineOf}). */
    static String abs(Path p) {
        return WorkspaceRef.of(p.toString()).root();
    }

    /**
     * A path git printed while working in {@code context}: relative to it, or absolute on the same machine (given back
     * its machine, so it routes there too).
     */
    static Path there(Path context, String printed) {
        String q = slashes(printed.strip());
        if (!absolute(q)) {
            return context.resolve(q);
        }
        WorkspaceRef c = WorkspaceRef.of(context.toString());
        return c.isLocal() ? Path.of(q) : on(c.worker(), q);
    }
}
