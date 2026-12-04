package com.superagent.core.connector;

import java.time.Instant;

/**
 * An MCP server added by an administrator for agents to use. {@code endpoint} is the stdio command line (split on
 * whitespace) or the server URL; {@code tokenEnv} names the environment variable a stdio server reads its token from.
 */
public record Connector(
        String id,
        String name,
        String description,
        ConnectorKind kind,
        ConnectorAuthMethod authMethod,
        boolean enabled,
        ConnectorTransport transport,
        String endpoint,
        String tokenEnv,
        Instant createdAt,
        Instant updatedAt,
        /** What kind of system it stands for, for grouping on the page; never null. */
        ConnectorCategory category,
        /**
         * Required: set up once by an administrator with the company's own account, and usable by everyone without
         * authorizing. Optional: each employee authorizes it with their own account before agents can act as them.
         */
        boolean required) {

    public Connector(String id, String name, String description, ConnectorKind kind, ConnectorAuthMethod authMethod,
                     boolean enabled, ConnectorTransport transport, String endpoint, String tokenEnv,
                     Instant createdAt, Instant updatedAt, ConnectorCategory category) {
        this(id, name, description, kind, authMethod, enabled, transport, endpoint, tokenEnv, createdAt, updatedAt,
                category, false);
    }

    public Connector withRequired(boolean value) {
        return new Connector(id, name, description, kind, authMethod, enabled, transport, endpoint, tokenEnv,
                createdAt, updatedAt, category, value);
    }
}
