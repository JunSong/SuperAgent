package com.superagent.api.provider;

import java.time.Instant;
import java.util.List;

/**
 * A model-vendor CLI for the admin UI: catalogue spec (name, binary)
 * merged with its live status and fetched model list. {@code supported=false}
 * entries are display-only — their status and models are not checked yet.
 */
public record ProviderDto(
        String id,
        String key,
        String name,
        String cli,
        boolean enabled,
        /** Tasks and chat run on it (model list, inference checks). */
        boolean supported,
        /** Its version is checked (supported ones, plus CLIs that are only installed on the Workers). */
        boolean installable,
        /** The vendor's release isn't stable yet. */
        boolean preview,
        boolean installed,
        boolean canInfer,
        String currentVersion,
        String status,
        List<ProviderModelDto> models,
        /** Where the model list came from (e.g. "codex debug models", "GET /v1/models"), or null. */
        String modelsSource,
        String modelsError,
        Instant modelsCheckedAt,
        Instant lastCheckedAt,
        Instant createdAt,
        /** A round of model checks is running since then (models checked before it show as being checked), else null. */
        Instant checkingSince,
        /** Tokens the background checks of this CLI used in the last 24 hours (model and key checks). */
        long checkTokens24h,
        /** Whether this company may import the server machine's own keys (the built-in company only). */
        boolean machineImport) {
}
