package com.superagent.core.notice;

/**
 * Domain events the to-do page is built from. Modules publish them (Spring application events) when
 * something happens; the notice service listens, so no module needs to know about the to-do page.
 */
public final class NoticeEvents {

    private NoticeEvents() {
    }

    /** {@code owner} has used {@code percent} (50, 80, 90, 100) of this month's quota: {@code used} of {@code limit} USD. */
    public record QuotaReached(String owner, int percent, double used, double limit, java.time.LocalDate resetsOn) {
    }

    /**
     * A task changed status. {@code agentId} is set when an agent created it (only at creation);
     * {@code status} is the lower-case task status; {@code result} is the agent's final reply when it finished.
     * {@code repeated}: it waits again on the same question the owner was already told about (no news to tell).
     * {@code retrying}: it failed but will be tried again, so the chat that set it off hears nothing yet.
     */
    public record TaskStatusChanged(String taskId, String owner, String title, String source, String status,
                                    String error, String agentId, String result, boolean repeated, boolean retrying) {

        public TaskStatusChanged(String taskId, String owner, String title, String source, String status,
                                 String error, String agentId, String result, boolean repeated) {
            this(taskId, owner, title, source, status, error, agentId, result, repeated, false);
        }

        public TaskStatusChanged(String taskId, String owner, String title, String source, String status,
                                 String error, String agentId, String result) {
            this(taskId, owner, title, source, status, error, agentId, result, false, false);
        }

        public TaskStatusChanged(String taskId, String owner, String title, String source, String status,
                                 String error, String agentId) {
            this(taskId, owner, title, source, status, error, agentId, null, false, false);
        }
    }

    /** A running task's milestone worth telling the chat that set it off (not a status change). */
    public record TaskNote(String taskId, String owner, String title, String text) {
    }

    /** The user's SuperAgent proposed a plan ({@code open}) or the plan was approved / replaced. */
    public record PlanChanged(String owner, String planId, String summary, boolean open) {
    }

    /** A to-do extracted from received messages was created or changed; status is open | tasked | done | dismissed. */
    public record InboxTodoChanged(String todoId, String owner, String title, String detail, String requester,
                                   String due, String source, String status, String taskId) {
    }

    /**
     * A requirement started or stopped waiting on a person ({@code needs}: approve / confirm_done / stuck, null when
     * nothing waits any more). Goes to its owner's to-do page.
     */
    public record RequirementNeedsYou(String owner, String projectId, String key, String label, String title,
                                      String needs, String note) {
    }

    /** {@code username} was invited to collaborate on someone else's agent. */
    public record AgentShared(String agentId, String agentName, String username, String byName) {
    }

    /**
     * The default model stopped working and conversations moved to {@code inUse} ({@code down}), or it works again
     * ({@code down} false). For the admins.
     */
    public record DefaultModelChanged(String defaultModel, String inUse, boolean down, String reason) {
    }

    /** The user ignored an item; the module that owns what it is about may react (e.g. dismiss the to-do). */
    public record NoticeIgnored(String owner, String linkType, String linkId) {
    }

    /**
     * The company's external requirement source needs an administrator: a tool it relied on is gone or changed shape,
     * or it answered a call with an argument error. Goes to every administrator, once per reason.
     */
    public record RequirementSourceNeedsReview(String reason) {
    }

    /** SuperAgent confirmed something for {@code owner}; {@code revoked}: the owner took it back. */
    public record ProxyConfirmed(String recordId, String owner, String type, String objectType, String objectId, String reason,
                                 boolean revocable, boolean revoked) {
    }

    /** SuperAgent could not confirm something for {@code owner} and handed it back to them. */
    public record ProxyRefer(String owner, String type, String objectType, String objectId, String reason) {
    }
}
