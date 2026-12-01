package com.superagent.orchestrator;

import com.superagent.core.chat.ChatMessage;
import com.superagent.core.chat.MessageRole;
import com.superagent.core.agent.SuperAgentWork;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

/** The SuperAgent's timing and follow-up rules, kept free of I/O so they can be checked on their own. */
final class SuperAgentInbox {

    /** User messages and system notes after the cursor, oldest first (replies are the agent's own). */
    static List<ChatMessage> pending(List<ChatMessage> all, Instant after) {
        return all.stream()
                .filter(m -> m.role() != MessageRole.ASSISTANT)
                .filter(m -> after == null || m.createdAt().isAfter(after))
                .toList();
    }

    /**
     * A round starts once input has gone quiet for {@code quiet}, or the oldest waiting message has waited
     * {@code maxWait} (so someone who keeps typing still gets an answer), or right away when asked to.
     */
    static boolean due(List<ChatMessage> pending, Instant now, Duration quiet, Duration maxWait, boolean immediate) {
        if (pending.isEmpty()) {
            return false;
        }
        Instant first = pending.get(0).createdAt();
        Instant last = pending.get(pending.size() - 1).createdAt();
        return immediate || !last.plus(quiet).isAfter(now) || !first.plus(maxWait).isAfter(now);
    }

    /** How the work history words a task's status: anything not waiting or over is work under way. */
    static String workStatus(String taskStatus) {
        return over(taskStatus) || SuperAgentWork.NEEDS_CONFIRMATION.equals(taskStatus) ? taskStatus : SuperAgentWork.RUNNING;
    }

    static boolean over(String status) {
        return switch (status) {
            case "done", "error", "stopped", "deleted" -> true;
            default -> false;
        };
    }

    /** What the chat is told when work ends; null when there is nothing to say (the user stopped or deleted it). */
    static String ended(String title, String who, String status, String text) {
        String detail = text == null || text.isBlank() ? "" : "\n\n" + text;
        return switch (status) {
            case "done" -> "任务「" + title + "」完成了（" + who + "）。" + detail;
            case "error" -> "任务「" + title + "」失败了（" + who + "）。" + detail;
            default -> null;
        };
    }

    private SuperAgentInbox() {
    }
}
