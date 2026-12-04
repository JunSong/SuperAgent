package com.superagent.core.verification;

import java.time.Instant;

/** A sent code, kept as a hash. Not tied to a company: it exists before anyone has signed in. */
public record VerificationCode(
        String id,
        String phone,
        String ip,
        String codeHash,
        Instant expiresAt,
        boolean used,
        int failures,
        Instant lockedUntil,
        Instant createdAt) {
}
