package com.superagent.api.user;

import java.time.Instant;

/** One external sign-in identity bound to an employee, for the admin user page. */
public record UserIdentityDto(
        String userId,
        String provider,
        String externalId,
        String displayName,
        Instant createdAt) {
}