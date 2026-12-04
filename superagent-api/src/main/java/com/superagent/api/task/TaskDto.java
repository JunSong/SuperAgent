package com.superagent.api.task;

import java.math.BigDecimal;
import java.time.Instant;

/**
 * A task for list/summary views. Enum fields are lowercase strings; the heavy
 * {@code brief} and the execution stream live in {@link TaskDetailDto}.
 */
public record TaskDto(
        String id,
        String title,
        String source,
        String repo,
        String branch,
        String flow,
        String status,
        int progress,
        BigDecimal spend,
        String model,
        String createdBy,
        String error,
        Instant createdAt,
        Instant startedAt,
        Instant finishedAt,
        Instant updatedAt,
        String agentType,
        /** The agent session the task runs in (resumed for every steering message), or null before it starts. */
        String sessionId,
        String workspaceDir,
        /**
         * This process's hold on that session: busy | reserved (paused for confirmation) | idle |
         * in_use (held by another task) | released (not loaded, e.g. after a restart — resumed on demand).
         * Null before the task starts.
         */
        String sessionState,
        /** The tier it ran at, when tiers are on; {@code model} is the model that tier meant. */
        String tier,
        /** The chat reply that set it off, in an agent's list of its tasks; null elsewhere. */
        String originMessageId,
        /** The complex task this is a subtask of, or null. */
        String parentId,
        /** The task this one carries on from, or null. */
        String continuesFrom,
        /** Its topic tags. */
        java.util.List<String> tags,
        /** The agent it runs as (the one that set it off), or null. */
        String agentId,
        String agentName,
        /** A complex task's subtasks: how many, and how many have finished (done, failed for good or stopped). */
        int subtasks,
        int subtasksFinished,
        /** What it cost with its subtasks' spend added in (equal to {@code spend} for any other task). */
        BigDecimal totalSpend,
        /** Its number in the company (1, 2, 3…), the short id people quote; null if it has none yet. */
        Long number,
        /** The tasks it waits for before it starts (not done yet); empty once it may start. */
        java.util.List<TaskRefDto> waitingFor,
        /** Why it can't start on its own (a task it waits for failed or was stopped), or null. */
        String blocked,
        /** The work type it runs by (a task of kind worktype), or null. */
        String workType,
        /** Its kind's name for people when a plugin brings the kind (「编码」), else null. */
        String kindLabel,
        /** Whether its kind splits the work into subtasks that run side by side (then it sums them up). */
        boolean splits,
        /** The requirement it is done for, as shown (#12), or null. */
        String requirement,
        /** The title of that requirement, filled on the task's detail only (not in lists), or null. */
        String requirementTitle,
        /** Where to open that requirement, "projectId|key" (projectId empty for the company pool), detail only, or null. */
        String requirementLink,
        /**
         * Every requirement the task serves, in the order they were linked: prefix fields above take the first.
         * Detail only (empty in lists), like {@code requirementTitle}.
         */
        java.util.List<RequirementRef> requirements) {
}
