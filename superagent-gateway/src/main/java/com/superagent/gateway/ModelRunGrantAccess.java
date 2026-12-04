package com.superagent.gateway;

import java.util.Optional;

/**
 * Resolves and re-checks opaque run tokens for inbound gateway HTTP and before each upstream hop.
 * {@link ModelRunGrants} is the in-memory implementation; a signed-token or DB-backed one can replace it
 * without changing {@link com.superagent.web.gateway.GatewayController} or {@link UpstreamProxy}.
 */
public interface ModelRunGrantAccess {

    /** Resolves a Bearer (or raw) token for an inbound gateway call; throws if missing / expired / revoked. */
    ModelRunGrant require(String authorizationHeader);

    Optional<ModelRunGrant> find(String token);

    /**
     * Re-reads the live grant and rejects if it is no longer usable (revoke between inbound auth and
     * upstream send, or mid-failover). Throws {@link ModelRunGrants.UnauthorizedGatewayException}.
     */
    void requireUsable(ModelRunGrant grant);
}
