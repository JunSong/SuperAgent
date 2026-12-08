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

    /** {@code path} on {@code worker}'s machine (null: this server). */
    static Path on(String worker, String path) {
        return worker == null ? Path.of(path) : Path.of(new WorkspaceRef(worker, path).text());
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
        Path q = Path.of(printed.strip());
        if (!q.isAbsolute()) {
            return context.resolve(q);
        }
        WorkspaceRef c = WorkspaceRef.of(context.toString());
        return c.isLocal() ? q : on(c.worker(), q.toString());
    }
}
