package com.superagent.core.chat;

/**
 * Kinds of streamed events an agent emits while producing a reply. These are the
 * normalised event types SuperAgent exposes, independent of any one CLI's wire
 * format.
 */
public enum AgentEventType {

    /** Session/bootstrap info, e.g. the agent's session id becoming known. */
    SYSTEM,

    /** Incremental reasoning / thinking text. */
    THINKING,

    /** Incremental assistant output text. */
    TEXT,

    /** The agent invoked a tool. */
    TOOL_USE,

    /** A tool returned a result. */
    TOOL_RESULT,

    /** Terminal event for a turn: the final result/summary. */
    RESULT,

    /** Cost/usage metadata for a turn (e.g. total_cost_usd); not shown in the output stream. */
    USAGE,

    /**
     * The tokens a run used, exactly as its CLI counted them: a JSON array of {@link com.superagent.core.usage.TokenUsage},
     * one per model. Not shown and not stored with the run's events: the usage records keep it.
     */
    TOKENS,

    /**
     * The CLI compacted the conversation's context to keep going (its own feature, not ours). Payload: JSON
     * {@code {"trigger":"auto|manual|inferred","pre":tokens,"post":tokens}}, the token counts when known.
     */
    COMPACTED,

    /** Something failed. */
    ERROR
}
