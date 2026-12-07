package com.superagent.core.usage;

import java.time.Instant;

/**
 * One model's tokens in one run, on the person who pays. {@code costUsd} is the estimate at the time, from list
 * prices (null when the model has no known price); {@code cliCostUsd} what the CLI said, when it says;
 * {@code projectId} is the project the run belonged to when recorded (null when none / unknown);
 * {@code contextTokens} the largest context a single request read (0 when the CLI doesn't say), which is what tells
 * how big the conversation actually was, unlike the sum over its requests.
 *
 * <p>Where it came from and how the run went: {@code messageId} the chat reply or task turn, {@code projectId} the
 * project its agent or task is in, {@code step} a task's step; {@code requests} API requests made (0 = not reported),
 * {@code toolCalls} tools called, {@code durationMs} how long the run took, {@code outcome} ok / error / stopped
 * (null on records from before these were kept).
 *
 * <p>{@code runId} is the managed-gateway run identity for settlement shadowing; {@code sessionId} stays the
 * chat/task session key (never the run id). {@code account}: {@link #LOCAL} for a run on an employee's own computer
 * on its CLI's own sign-in (not counted against quotas), else null (the company's).
 */
public record UsageRecord(String id, Instant at, String user, String source, String agentId, String taskId,
                          String sessionId, String cli, String model, long input, long cacheRead, long cacheWrite,
                          long cacheWrite1h, long output, long reasoning, long contextTokens, Double costUsd,
                          Double cliCostUsd, String messageId, String projectId, String step, int requests,
                          int toolCalls, long durationMs, String outcome, String runId, String account) {

    public static final String LOCAL = "local";

    public UsageRecord(String id, Instant at, String user, String source, String agentId, String taskId,
                       String sessionId, String cli, String model, long input, long cacheRead, long cacheWrite,
                       long cacheWrite1h, long output, long reasoning, long contextTokens, Double costUsd,
                       Double cliCostUsd, String messageId, String projectId, String step, int requests,
                       int toolCalls, long durationMs, String outcome, String runId) {
        this(id, at, user, source, agentId, taskId, sessionId, cli, model, input, cacheRead, cacheWrite, cacheWrite1h,
                output, reasoning, contextTokens, costUsd, cliCostUsd, messageId, projectId, step, requests, toolCalls,
                durationMs, outcome, runId, null);
    }

    /** On the employee's own account on their computer: theirs, not the company's to count against a quota. */
    public boolean localAccount() {
        return LOCAL.equals(account);
    }

    /** Rows / callers without the where-from / how-it-went details or a managed run id. */
    public UsageRecord(String id, Instant at, String user, String source, String agentId, String taskId,
                       String sessionId, String cli, String model, long input, long cacheRead, long cacheWrite,
                       long cacheWrite1h, long output, long reasoning, long contextTokens, Double costUsd,
                       Double cliCostUsd) {
        this(id, at, user, source, agentId, taskId, sessionId, cli, model, input, cacheRead, cacheWrite, cacheWrite1h,
                output, reasoning, contextTokens, costUsd, cliCostUsd, null, null, null, 0, 0, 0, null, null);
    }

    /** Gateway settlements and other callers with a managed run id but no where-from / how-it-went details. */
    public UsageRecord(String id, Instant at, String user, String source, String agentId, String taskId,
                       String sessionId, String cli, String model, long input, long cacheRead, long cacheWrite,
                       long cacheWrite1h, long output, long reasoning, long contextTokens, Double costUsd,
                       Double cliCostUsd, String runId) {
        this(id, at, user, source, agentId, taskId, sessionId, cli, model, input, cacheRead, cacheWrite, cacheWrite1h,
                output, reasoning, contextTokens, costUsd, cliCostUsd, null, null, null, 0, 0, 0, null, runId);
    }

    /** Callers that don't carry a managed run id. */
    public UsageRecord(String id, Instant at, String user, String source, String agentId, String taskId,
                       String sessionId, String cli, String model, long input, long cacheRead, long cacheWrite,
                       long cacheWrite1h, long output, long reasoning, long contextTokens, Double costUsd,
                       Double cliCostUsd, String messageId, String projectId, String step, int requests,
                       int toolCalls, long durationMs, String outcome) {
        this(id, at, user, source, agentId, taskId, sessionId, cli, model, input, cacheRead, cacheWrite, cacheWrite1h,
                output, reasoning, contextTokens, costUsd, cliCostUsd, messageId, projectId, step, requests, toolCalls,
                durationMs, outcome, null);
    }

    public long total() {
        return input + cacheRead + cacheWrite + output;
    }
}
