package com.superagent.core.process;

import java.io.IOException;

/**
 * Starts the processes a run needs: an agent CLI, git and checks in a task's repository, a connector's MCP server, a
 * probe. Callers say what to run; where it runs (this machine, a Worker), its environment allowlist, the sandbox and
 * tracking for shutdown are the launcher's. The one place a process is started on anyone's behalf.
 */
public interface ProcessLauncher {

    /** Starts it, or throws: an {@link IOException} means nothing was started. */
    LaunchedProcess launch(LaunchSpec spec) throws IOException;
}
