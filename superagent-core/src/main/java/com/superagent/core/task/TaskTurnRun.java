package com.superagent.core.task;

import java.time.Instant;

/**
 * A task turn whose CLI runs on a Worker, kept while it runs: should the control plane restart meanwhile, the turn
 * that picks the task up again takes that process back ({@link com.superagent.core.process.RunAdoption}) instead of
 * starting another. Its tokens are kept only as hashes, to match what the running CLI presents.
 *
 * @param messageId the turn's message (its events are kept under it)
 * @param runKey    the id its process runs under on the Worker
 * @param step      the flow step the turn is for (null: the task's own turn)
 * @param sessionId the CLI conversation it continues
 */
public record TaskTurnRun(String taskId, String messageId, String runKey, String worker, String step, String sessionId,
                          String mcpTokenHash, String gatewayTokenHash, Instant startedAt) {
}
