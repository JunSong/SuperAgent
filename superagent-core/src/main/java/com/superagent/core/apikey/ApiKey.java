package com.superagent.core.apikey;

import java.time.Instant;

/**
 * One company API key: a single secret that may serve two endpoints — an OpenAI-compatible base URL and an
 * Anthropic-compatible one. The CLIs a company runs are pointed at these; runs pick a CLI by the model's vendor and
 * inject the key with the matching protocol.
 *
 * <p>{@code status}: unknown | ok | error. The key is encrypted at rest ({@code keyCipher}); nothing outside the
 * provider layer decrypts it.
 */
public record ApiKey(
        String id,
        String name,
        String openaiBaseUrl,
        String anthropicBaseUrl,
        String keyCipher,
        boolean anthropicBearer,
        boolean enabled,
        int priority,
        String status,
        String lastError,
        Instant checkedAt,
        Instant createdAt,
        Instant updatedAt) {

    public static final String UNKNOWN = "unknown";
    public static final String OK = "ok";
    public static final String ERROR = "error";

    public ApiKey withEnabled(boolean on) {
        return new ApiKey(id, name, openaiBaseUrl, anthropicBaseUrl, keyCipher, anthropicBearer, on, priority,
                status, lastError, checkedAt, createdAt, Instant.now());
    }

    public ApiKey withPriority(int next) {
        return new ApiKey(id, name, openaiBaseUrl, anthropicBaseUrl, keyCipher, anthropicBearer, enabled, next,
                status, lastError, checkedAt, createdAt, Instant.now());
    }

    public ApiKey withStatus(String newStatus, String error, Instant at) {
        return new ApiKey(id, name, openaiBaseUrl, anthropicBaseUrl, keyCipher, anthropicBearer, enabled, priority,
                newStatus, error, at, createdAt, Instant.now());
    }
}
