package com.superagent.runtime.workspace;

import com.superagent.core.workspace.WorkspaceFiles;

/** The workspace files every caller goes through; static like the process launcher, for the same reasons. */
public final class Workspaces {

    private static final WorkspaceFiles LOCAL = new LocalWorkspaceFiles();
    private static volatile WorkspaceFiles files = LOCAL;

    private Workspaces() {
    }

    /** Where every workspace is reached: this machine's, or one that reaches a Worker's there. */
    public static WorkspaceFiles files() {
        return files;
    }

    /** This machine's own. */
    public static WorkspaceFiles local() {
        return LOCAL;
    }

    /** Puts {@code routing} in front (it reaches this machine's workspaces through {@link #local()}). */
    public static void use(WorkspaceFiles routing) {
        files = routing;
    }
}
