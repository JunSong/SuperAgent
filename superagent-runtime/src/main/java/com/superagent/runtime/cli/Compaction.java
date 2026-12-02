package com.superagent.runtime.cli;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

/**
 * Compaction is the CLI's own way of carrying on when a conversation's context grows too large; SuperAgent only
 * notices it and says so. A CLI that reports it (Claude Code's {@code compact_boundary}, Codex's {@code compacted}
 * rollout item) is taken at its word; for the others it is inferred: within one conversation the context only grows,
 * so a turn that reads far less than the one before was compacted.
 */
public final class Compaction {

    private static final ObjectMapper JSON = new ObjectMapper();

    /** Below this the previous context is too small for a drop to mean anything. */
    static final long INFER_MIN_BEFORE = 30_000;
    /** The new context has to be at most this share of the old one. */
    static final double INFER_MAX_SHARE = 0.7;

    private Compaction() {
    }

    /** The {@link com.superagent.core.chat.AgentEventType#COMPACTED} payload; a count of 0 is left out (unknown). */
    public static String payload(String trigger, long pre, long post) {
        ObjectNode n = JSON.createObjectNode().put("trigger", trigger == null || trigger.isBlank() ? "auto" : trigger);
        if (pre > 0) {
            n.put("pre", pre);
        }
        if (post > 0) {
            n.put("post", post);
        }
        return n.toString();
    }

    /** Whether a turn whose largest request read {@code context} tokens, after one that read {@code before}, was compacted. */
    public static boolean inferred(long before, long context) {
        return before >= INFER_MIN_BEFORE && context > 0 && context <= before * INFER_MAX_SHARE;
    }

    /** The CLI failed because the conversation no longer fits the model's context (it didn't, or couldn't, compact). */
    public static boolean overflow(String error) {
        if (error == null) {
            return false;
        }
        String e = error.toLowerCase(java.util.Locale.ROOT);
        return OVERFLOW.stream().anyMatch(e::contains);
    }

    private static final java.util.List<String> OVERFLOW = java.util.List.of("prompt is too long", "context_length_exceeded",
            "maximum context length", "context window", "context length", "input is too long", "too many tokens",
            "上下文过长", "上下文超长", "超出上下文");
}
