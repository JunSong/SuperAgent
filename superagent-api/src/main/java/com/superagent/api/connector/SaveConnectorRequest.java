package com.superagent.api.connector;

/**
 * Create or update an MCP connector (administrators). Enum fields are lowercase strings. {@code secret} is the
 * company token for shared_token; blank keeps the stored one.
 */
public record SaveConnectorRequest(
        String name,
        String description,
        /** none (default) | shared_token | personal_token | oauth */
        String authMethod,
        /** stdio (default) | http | sse */
        String transport,
        String endpoint,
        String tokenEnv,
        String secret,
        Boolean enabled,
        /** code | docs | collab | infra | other; null or blank keeps the connector's, OTHER for a new one. */
        String category,
        /** Required (the company's own account, everyone uses it) or optional (each employee authorizes); null keeps it. */
        Boolean required) {

    public SaveConnectorRequest(String name, String description, String authMethod, String transport, String endpoint,
                                String tokenEnv, String secret, Boolean enabled, String category) {
        this(name, description, authMethod, transport, endpoint, tokenEnv, secret, enabled, category, null);
    }
}
