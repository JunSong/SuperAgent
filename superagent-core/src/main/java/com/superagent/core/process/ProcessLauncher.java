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

    /**
     * The run under {@code key} on {@code worker}, held after a restart for its turn to take back, won't be taken
     * back (its turn goes another way): it is ended. Nothing when there is no such run.
     */
    default void discard(String worker, String key) {
    }

    /** Whether a run under {@code key} is held on {@code worker} after a restart, for its turn to take back. */
    default boolean holds(String worker, String key) {
        return false;
    }

    /**
     * The control plane is going down: the run under {@code key} goes on on {@code worker}, for the next start to take
     * back. Whatever waits on it here is let go (its output ends, as if lost) and can no longer end it.
     */
    default void release(String worker, String key) {
    }
}
