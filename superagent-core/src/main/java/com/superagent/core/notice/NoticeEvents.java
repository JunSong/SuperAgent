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

    /** A channel's connection has failed and stayed down: administrators should look before messages are missed. */
    public record ChannelUnhealthy(String channel, String reason) {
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

    /**
     * A project task handed to a person moved on: {@code state} is assigned / accepted / blocked / done / rejected
     * (the task's {@code humanState}, lower case), {@code reason} what they said when they blocked it or turned it
     * down. {@code owner} is who the work was asked for (the task's creator, the one who dispatched it);
     * {@code assigneeId} the person on it. A task assigned to someone waits on them; a refusal or a block comes back
     * to whoever asked.
     */
    public record HumanTaskChanged(String taskId, String owner, String title, String assigneeId, String state,
                                   String reason) {
    }

    /**
     * A project task handed to a person was not taken within the time limit: {@code owner} is who asked for the work
     * (the task's creator), {@code assigneeId} the person it waits on, {@code hours} how long it has been assigned.
     * The person is reminded, the asker is told, and the project's SuperAgent gets the task back to rearrange.
     */
    public record HumanTaskOverdue(String taskId, String owner, String title, String assigneeId, long hours) {
    }

    /**
     * A coding task's delivery stopped for a person to merge it: {@code where} is the branch (or repository) it waits
     * in. Goes to the person the work was asked for.
     */
    public record TaskMergeWaiting(String taskId, String owner, String title, String where) {
    }

    /**
     * A delivery has waited for its merge past the time limit: {@code owner} is who started the task, {@code where}
     * the branch (or repository) it waits in, {@code hours} how long it has been waiting. The project owner and its
     * reviewers are reminded so the queue cannot stall on one unavailable reviewer.
     */
    public record TaskMergeOverdue(String taskId, String owner, String title, String where, long hours) {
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

    /**
     * A person changed a requirement in project {@code projectId} (created, edited, moved, approved, asked): what the
     * project SuperAgent's command queue is told about. {@code eventId} is the trail event's id (a dedupe key).
     */
    public record RequirementChanged(String projectId, String key, String label, String title, String action,
                                     String detail, String reason, String actor, String eventId) {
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
