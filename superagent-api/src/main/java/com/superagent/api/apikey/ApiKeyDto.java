package com.superagent.api.apikey;

import java.time.Instant;
import java.util.List;

/**
 * One shared API key: a name, its OpenAI-compatible and Anthropic-compatible base URLs (either may be blank), and
 * what the console may show about it (a hint, never the key). Null on a save keeps a field as it was; a blank key on
 * an update keeps the stored one.
 */
public record ApiKeyDto(String id, String name, String openaiBaseUrl, String anthropicBaseUrl, String keyHint,
                        boolean anthropicBearer, boolean enabled, int priority, String status, String lastError,
                        Instant checkedAt) {

    public record Save(String name, String openaiBaseUrl, String anthropicBaseUrl, String apiKey,
                       Boolean anthropicBearer, Boolean enabled) {
    }

    public record SetEnabled(boolean enabled) {
    }

    public record Order(List<String> ids) {
    }

    /** What an import from the server's own CLI config found and added to the pool. */
    public record ImportResult(int found, int added, int kept) {
    }

    /**
     * One model a key can reach, the CLI that should run it (its vendor's own, or a protocol-compatible one), and its
     * last inference status through that CLI ({@code ok} / {@code error}; null = not checked yet).
     */
    public record Discovered(String id, String cli, String source, String status, String keyName) {
    }
}
