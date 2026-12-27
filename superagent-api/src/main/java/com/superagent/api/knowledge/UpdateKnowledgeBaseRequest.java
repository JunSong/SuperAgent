package com.superagent.api.knowledge;

/** Changing a knowledge base: name, connection, enable / disable. Null fields stay as they are. */
public record UpdateKnowledgeBaseRequest(
        String name,
        String endpoint,
        String config,
        Boolean enabled,
        String authMode,
        KnowledgeOAuthSettings oauth,
        /** For an MCP base: the MCP-list server it searches with each employee's own authorization. */
        String connectorId) {

    public UpdateKnowledgeBaseRequest(String name, String endpoint, String config, Boolean enabled, String authMode) {
        this(name, endpoint, config, enabled, authMode, null, null);
    }

    public UpdateKnowledgeBaseRequest(String name, String endpoint, String config, Boolean enabled, String authMode,
                                      KnowledgeOAuthSettings oauth) {
        this(name, endpoint, config, enabled, authMode, oauth, null);
    }
}
