package com.superagent.core.user;

import java.time.Instant;

/**
 * An external sign-in identity (WeCom user id, OIDC subject or email) bound to an employee. One employee has at most
 * one identity per provider, and an identity belongs to exactly one employee in its company.
 */
public record UserIdentity(
        String userId,
        String provider,
        String externalId,
        String displayName,
        Instant createdAt,
        Instant updatedAt) {
}