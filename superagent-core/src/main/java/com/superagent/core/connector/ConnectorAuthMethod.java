package com.superagent.core.connector;

/**
 * How an MCP connector authenticates. {@code SHARED_TOKEN} is one token the administrator enters for the
 * whole company; {@code PERSONAL_TOKEN} and {@code OAUTH} are per employee (each authorizes with their own
 * account), so an agent acts with the identity of whoever it is working for. {@code SHARED_AND_PERSONAL}
 * holds both: the company token stays server-side (reads, background work), and an agent run only ever
 * gets the run initiator's own credential.
 */
public enum ConnectorAuthMethod {
    NONE,
    SHARED_TOKEN,
    PERSONAL_TOKEN,
    OAUTH,
    SHARED_AND_PERSONAL;

    public boolean personal() {
        return this == PERSONAL_TOKEN || this == OAUTH || this == SHARED_AND_PERSONAL;
    }
}
