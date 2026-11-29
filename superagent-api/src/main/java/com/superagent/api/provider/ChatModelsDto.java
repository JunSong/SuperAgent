package com.superagent.api.provider;

import java.util.List;

/**
 * The models a chat may be switched to, for the composer's picker: every model that can run now, by tier.
 * {@code defaultModel}: what a chat runs on when nobody picks (the admin's default, or its stand-in).
 */
public record ChatModelsDto(String defaultModel, List<Model> models) {

    /** {@code vendor}: who makes it (anthropic, openai, …); {@code tier}: basic / standard / advanced. */
    public record Model(String id, String cli, String vendor, String tier, Double input, Double output) {
    }
}
