package com.superagent.core.advancement;

import java.time.Instant;

/**
 * Where advancement stands on one work item, for the question it waits on now ({@code questionId}). {@code state}:
 * {@link #OPEN} not looked at yet, {@link #HANDLED} acted on (answered, sent for another round), {@link #ESCALATED}
 * left to the person. {@code autoSteps}: how many times it was acted on in all; {@code retried}: whether it already had
 * its round on a stronger model. {@code leaseUntil}: while set and in the future, one advancer holds it.
 */
public record WorkItem(
        WorkItemType type,
        String refId,
        String owner,
        String projectId,
        WaitKind waitKind,
        String questionId,
        String state,
        int autoSteps,
        boolean retried,
        String lastAction,
        String lastReason,
        Instant remindAt,
        boolean reminded,
        Instant leaseUntil,
        Instant createdAt,
        Instant updatedAt) {

    public static final String OPEN = "open";
    public static final String HANDLED = "handled";
    public static final String ESCALATED = "escalated";

    public static WorkItem open(WorkItemType type, String refId, String owner, String projectId, WaitKind kind,
                                String questionId, Instant now) {
        return new WorkItem(type, refId, owner, projectId, kind, questionId, OPEN, 0, false, null, null, null, false,
                null, now, now);
    }

    /** The same item, waiting on another question now: acted-on counters carry over, the rest starts afresh. */
    public WorkItem asking(WaitKind kind, String newQuestionId, Instant now) {
        return new WorkItem(type, refId, owner, projectId, kind, newQuestionId, OPEN, autoSteps, retried, lastAction,
                lastReason, null, false, leaseUntil, createdAt, now);
    }

    public WorkItem acted(AdvanceAction action, String reason, Instant now) {
        return new WorkItem(type, refId, owner, projectId, waitKind, questionId, HANDLED, autoSteps + 1,
                retried || action == AdvanceAction.RETRY_STRONGER, action.name(), reason, null, false, leaseUntil,
                createdAt, now);
    }

    public WorkItem escalated(String reason, Instant remindAt, Instant now) {
        return new WorkItem(type, refId, owner, projectId, waitKind, questionId, ESCALATED, autoSteps, retried,
                AdvanceAction.ESCALATE.name(), reason, remindAt, false, leaseUntil, createdAt, now);
    }

    public WorkItem remindedNow(Instant now) {
        return new WorkItem(type, refId, owner, projectId, waitKind, questionId, state, autoSteps, retried, lastAction,
                lastReason, remindAt, true, leaseUntil, createdAt, now);
    }
}
