package com.superagent.core.tenant;

import java.time.Instant;

/**
 * A company using the system: everything else belongs to exactly one. {@code dataKeyCipher} is the company's own
 * data key, encrypted with the master key (envelope encryption); null until one is made. The limits override the
 * configured defaults when set (null = the default; 0 = unlimited); the company's administrators set them.
 */
public record Company(
        String id,
        String name,
        boolean enabled,
        String dataKeyCipher,
        Integer maxUsers,
        Integer maxRunningTasks,
        Double monthlyBudgetUsd,
        Instant createdAt,
        Instant updatedAt) {

    /**
     * Not a real organization: the company context for platform-level checks that touch no company's data (the MCP
     * self-check) and for pages shown before sign-in. A company's id is its organization's English name.
     */
    public static final String DEFAULT_ID = "superagent";

    /** A company on the configured default limits. */
    public Company(String id, String name, boolean enabled, String dataKeyCipher, Instant createdAt, Instant updatedAt) {
        this(id, name, enabled, dataKeyCipher, null, null, null, createdAt, updatedAt);
    }

    public Company withDataKey(String cipher) {
        return new Company(id, name, enabled, cipher, maxUsers, maxRunningTasks, monthlyBudgetUsd, createdAt, updatedAt);
    }

    /** The same company with its own limits; null leaves the platform default, 0 means unlimited. */
    public Company withLimits(Integer maxUsers, Integer maxRunningTasks, Double monthlyBudgetUsd) {
        return new Company(id, name, enabled, dataKeyCipher, maxUsers, maxRunningTasks, monthlyBudgetUsd, createdAt,
                updatedAt);
    }
}
