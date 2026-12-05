package com.superagent.plugin.api;

import com.superagent.core.chat.Cancellation;
import com.superagent.core.task.Task;
import com.superagent.core.task.TaskStatus;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/** One run of a harness on one task: the state it advances and the ways it can end. */
public final class HarnessRun {

    private final HarnessHost host;
    private final HarnessState state;
    private final Cancellation cancellation;
    private final String reply;
    private Task task;
    private boolean settled;
    private List<String> held; // non-null: run-log lines kept back until it's known whether this is a repeated stop

    public HarnessRun(HarnessHost host, Task task, HarnessState state, String reply, Cancellation cancellation) {
        this.host = host;
        this.task = task;
        this.state = state;
        this.reply = reply == null || reply.isBlank() ? null : reply.strip();
        this.cancellation = cancellation;
    }

    public Task task() {
        return task;
    }

    public HarnessState state() {
        return state;
    }

    /** What the user sent to answer the step the task waited on (null on a fresh or recovered run). */
    public String reply() {
        return reply;
    }

    public boolean cancelled() {
        return cancellation.isCancelled();
    }

    public HarnessHost.Turn turn(String prompt, String conversation, boolean first, String label) {
        return host.turn(task, prompt, conversation, first, label, cancellation);
    }

    /** A turn on {@code model} (null: the task's own) in the new conversation {@code conversation}. */
    public HarnessHost.Turn reviewTurn(HarnessHost.Model model, String prompt, String conversation, String label) {
        return reviewTurn(model, prompt, conversation, label, 0);
    }

    /** As above, ended by the platform after {@code maxTools} tool calls (0: no budget); see {@link HarnessHost.Turn#hitBudget()}. */
    public HarnessHost.Turn reviewTurn(HarnessHost.Model model, String prompt, String conversation, String label,
                                       int maxTools) {
        return host.reviewTurn(task, model, prompt, conversation, label, maxTools, cancellation);
    }

    /** A turn on {@code model} (null: the task's own) in a new conversation. */
    public HarnessHost.Turn turnOn(HarnessHost.Model model, String prompt, String conversation, String label) {
        return host.turnOn(task, model, prompt, conversation, label, cancellation);
    }

    /** A working turn on {@code model} (null: the task's own) in {@code conversation} ({@code first}: start it). */
    public HarnessHost.Turn workOn(HarnessHost.Model model, String prompt, String conversation, boolean first, String label) {
        return host.turnOn(task, model, prompt, conversation, first, label, cancellation);
    }

    /** As above, ended by the platform after {@code maxTools} tool calls (0: no budget); see {@link HarnessHost.Turn#hitBudget()}. */
    public HarnessHost.Turn workOn(HarnessHost.Model model, String prompt, String conversation, boolean first,
                                   String label, int maxTools) {
        return host.turnOn(task, model, prompt, conversation, first, label, maxTools, cancellation);
    }

    public void workIn(String dir) {
        task = host.workIn(task, dir);
    }

    public HarnessHost host() {
        return host;
    }

    public void note(String text) {
        if (held != null) {
            held.add(text);
        } else {
            host.note(task, text);
        }
    }

    /**
     * Before beginning {@code step} again after it stopped on a question: keeps the run log back until the step ends,
     * so stopping again on the same question (the user said "continue" but nothing changed) logs nothing new.
     */
    public void quietIfAskedAgain(HarnessState.Step step) {
        if (step.status == HarnessState.Status.WAITING && state.askedKey != null && state.askedKey.startsWith(step.key + "\n")) {
            held = new ArrayList<>();
        }
    }

    private void release(boolean write) {
        List<String> lines = held;
        held = null;
        if (write && lines != null) {
            lines.forEach(l -> host.note(task, l));
        }
    }

    public void begin(HarnessState.Step step) {
        begin(step, step.name);
    }

    /** {@code label}: how the run log heads the step (with its round, say). */
    public void begin(HarnessState.Step step, String label) {
        if (step.status != HarnessState.Status.RUNNING) {
            step.status = HarnessState.Status.RUNNING;
            step.startedAt = step.startedAt == null ? Instant.now() : step.startedAt;
            step.note = null;
            note("── " + label + " ──");
        }
        state.waitingOn = null;
        save();
        host.progress(task, progressAt(step, false));
    }

    public void done(HarnessState.Step step, String note) {
        release(true);
        state.rerunStep = null;
        state.askedKey = null; // past it: a later stop is news again
        state.lastFailure = null;
        step.status = HarnessState.Status.DONE;
        step.finishedAt = Instant.now();
        step.note = note;
        step.failedNote = null; // past it: a later failure is news again
        step.failedRetries = 0;
        save();
        host.progress(task, progressAt(step, true));
    }

    /** How the work is coming along: on the task's own page only, the chat it came from isn't told each round. */
    public void tell(String text) {
        host.progressNote(task, text);
    }

    public void save() {
        host.save(task, state);
    }

    /**
     * Stops at {@code step} until the user answers; {@code ask} is shown to them (with a continue button). Stopping again
     * on the same question (the user said "continue" but nothing changed) doesn't ask or notify them again.
     */
    public void waitFor(HarnessState.Step step, String ask) {
        waitFor(step, ask, com.superagent.core.advancement.WaitKind.BLOCKED, null);
    }

    /**
     * As {@link #waitFor(HarnessState.Step, String)}, saying why: what SuperAgent may do about it in the person's place.
     * {@code retryReply}: the reply that sends the same step round again (for a check or review that ran out of rounds).
     */
    public void waitFor(HarnessState.Step step, String ask, com.superagent.core.advancement.WaitKind kind, String retryReply) {
        state.waitKind = kind == null ? null : kind.name();
        state.retryReply = retryReply;
        String key = step.key + "\n" + ask;
        // Asked again, the run log of the step is left out and no one is notified again; but when the person just
        // replied, the answer is still said in the task, or their reply would seem to have gone nowhere.
        boolean repeated = key.equals(state.askedKey);
        release(!repeated);
        step.status = HarnessState.Status.WAITING;
        step.note = ask;
        state.waitingOn = step.key;
        state.askedKey = key;
        save();
        settled = true;
        if (!repeated) {
            host.ask(task, ask);
        } else if (reply != null) {
            host.ask(task, "还是没成功，情况和上次一样：\n" + ask);
        }
        host.settle(task, TaskStatus.NEEDS_CONFIRMATION, progressAt(step, false), null, null, repeated);
    }

    public void fail(HarnessState.Step step, String why) {
        fail(step, why, true);
    }

    /** {@code escalate}: false when a stronger model wouldn't help (the failure isn't the model's). */
    public void fail(HarnessState.Step step, String why, boolean escalate) {
        release(true);
        step.status = HarnessState.Status.FAILED;
        step.note = why;
        // Failing the same way again after a retry: the same input won't get a different answer (see TaskService.send).
        step.failedRetries = why != null && why.equals(step.failedNote) ? step.failedRetries + 1 : 0;
        step.failedNote = why;
        state.lastFailure = step.name + " 这一步：" + why;
        save();
        settled = true;
        host.settle(task, TaskStatus.ERROR, progressAt(step, false), null, why, false, escalate);
    }

    public void stopped(HarnessState.Step step) {
        release(true);
        step.status = HarnessState.Status.PENDING;
        save();
        settled = true;
        host.settle(task, TaskStatus.STOPPED, progressAt(step, false), null, null);
    }

    public void finish(String output) {
        release(true);
        save();
        settled = true;
        host.settle(task, TaskStatus.DONE, 100, output, null);
    }

    public boolean settled() {
        return settled;
    }

    private int progressAt(HarnessState.Step step, boolean done) {
        int n = state.steps.size();
        int i = state.indexOf(step) + (done ? 1 : 0);
        return Math.max(5, Math.min(99, Math.round(i * 100f / n)));
    }
}
