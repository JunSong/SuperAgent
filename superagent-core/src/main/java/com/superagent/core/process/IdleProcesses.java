package com.superagent.core.process;

/**
 * Processes kept alive between their uses (a conversation's CLI kept warm between turns): they hold a Worker's room
 * while doing nothing, so when it's full they're closed before anything waits for room (v0.4 §5).
 */
public interface IdleProcesses {

    /** Closes those kept on {@code worker} that aren't in use now; how many. */
    int closeIdle(String worker);
}
