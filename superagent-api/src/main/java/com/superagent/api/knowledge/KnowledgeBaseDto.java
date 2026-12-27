package com.superagent.api.knowledge;

import java.time.Instant;

/** One knowledge base as the configuration page sees it. */
public record KnowledgeBaseDto(
        String id,
        String name,
        String kind,
        String endpoint,
        boolean enabled,
        String authMode,
        String health,
        String lastError,
        Instant lastOkAt,
        boolean builtin,
        KnowledgeOAuthSettings oauth,
        String adapter,
        /** MCP bases: the MCP-list server it searches through; null for an address-based base. */
        String connectorId) {
}
