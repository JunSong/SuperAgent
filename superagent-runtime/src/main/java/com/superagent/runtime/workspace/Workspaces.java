package com.superagent.runtime.workspace;

import com.superagent.core.workspace.WorkspaceFiles;

/** The workspace files every caller goes through; static like the process launcher, for the same reasons. */
public final class Workspaces {

    private static volatile WorkspaceFiles files = new LocalWorkspaceFiles();

    private Workspaces() {
    }

    public static WorkspaceFiles files() {
        return files;
    }
}
