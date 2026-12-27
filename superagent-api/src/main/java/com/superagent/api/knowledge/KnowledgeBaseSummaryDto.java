package com.superagent.api.knowledge;

/** What any signed-in user may see about a knowledge base: enough to filter a search, no endpoint or error text. */
public record KnowledgeBaseSummaryDto(
        String id,
        String name,
        String kind,
        boolean enabled,
        String authMode,
        boolean builtin,
        /** An MCP base over an MCP-list server: where each person authorizes it (null for an adapter's connector). */
        String connectorId) {
}
