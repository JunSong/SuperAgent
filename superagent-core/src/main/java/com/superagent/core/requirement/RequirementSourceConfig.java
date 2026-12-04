package com.superagent.core.requirement;

import java.time.Instant;

/**
 * Where one company's requirements live (built in, or an external tool through a connector), and how that
 * tool's operations map onto ours. One row per company; the mapping is a single JSON document, read and
 * replaced as a whole.
 */
public record RequirementSourceConfig(String sourceKey, String connectorId, String mappingJson, State state,
                                      String confirmedBy, Instant confirmedAt, Instant updatedAt) {

    public static final String BUILTIN = "builtin";
    public static final String MCP = "mcp";

    public enum State {
        DRAFT, ACTIVE, NEEDS_REVIEW
    }

    /** A fresh company: built-in requirements, nothing confirmed. */
    public static RequirementSourceConfig builtin(Instant now) {
        return new RequirementSourceConfig(BUILTIN, null, null, State.ACTIVE, null, null, now);
    }

    /** The external source is in use (confirmed, plus any later tool change waiting on an admin). */
    public boolean configured() {
        return MCP.equals(sourceKey) && state != State.DRAFT && connectorId != null && mappingJson != null;
    }

    /** Usable without an administrator looking at it again: write operations are offered. */
    public boolean active() {
        return configured() && state == State.ACTIVE;
    }

    /** The company still lives on the built-in source (never configured, or not confirmed yet). */
    public boolean builtin() {
        return !configured();
    }

    public RequirementSourceConfig withState(State next) {
        return new RequirementSourceConfig(sourceKey, connectorId, mappingJson, next, confirmedBy, confirmedAt, Instant.now());
    }
}
