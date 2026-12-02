package com.superagent.core.chat;

import java.util.ArrayList;
import java.util.List;

/**
 * Cooperative cancellation handle for a running agent turn.
 *
 * <p>The orchestrator creates one per turn and can {@link #cancel()} it (e.g.
 * when the user hits stop). The {@link AgentRunner} registers how to abort the
 * work — typically destroying the CLI subprocess — via {@link #onCancel(Runnable)};
 * if cancellation already happened, the action runs immediately.
 *
 * <p>A {@link #child()} is one turn's own handle: cancelling it stops that turn only, while cancelling its parent
 * (the person's stop) stops the child too. It is how the platform ends a turn that went past its own budget without
 * the run looking stopped to anyone else.
 */
public final class Cancellation {

    private final List<Cancellation> children = new ArrayList<>();
    private Cancellation parent;
    private Runnable canceller;
    private boolean cancelled;

    /** Registers the action that aborts the run. Runs now if already cancelled. */
    public synchronized void onCancel(Runnable canceller) {
        this.canceller = canceller;
        if (cancelled && canceller != null) {
            canceller.run();
        }
    }

    /** Requests cancellation and triggers the registered action, if any (and every child's). */
    public void cancel() {
        List<Cancellation> kids;
        synchronized (this) {
            if (cancelled) {
                return;
            }
            cancelled = true;
            kids = List.copyOf(children);
            children.clear();
            if (canceller != null) {
                canceller.run();
            }
        }
        kids.forEach(Cancellation::cancel);
    }

    public synchronized boolean isCancelled() {
        return cancelled;
    }

    /** A handle for one turn: cancelling it ends that turn alone, cancelling this ends it as well. */
    public Cancellation child() {
        Cancellation child = new Cancellation();
        synchronized (this) {
            child.parent = this;
            if (cancelled) {
                child.cancel();
            } else {
                children.add(child);
            }
        }
        return child;
    }

    /** Whether this was cancelled while its parent was not: turned off by the platform, not by the person. */
    public synchronized boolean cancelledOnItsOwn() {
        return cancelled && (parent == null || !parent.isCancelled());
    }
}
