package com.superagent.api.knowledge;

import java.util.List;

/**
 * The company's embedding model for the built-in knowledge base's vectors. The endpoint and key are the company's
 * API Keys (OpenAI-compatible); only the model is chosen here.
 *
 * @param configured whether vectors are on: a model resolves and an API key is available
 * @param model the model vectors run on (the chosen one, else the default)
 * @param chosen the admin's pick; null when the default is used
 * @param defaultModel the default: the first embedding model the company's keys list; null when none
 * @param models the models the admin may choose from
 * @param textIndexed whether Chinese text search uses its 2-gram index (pg_bigm); false still answers, unindexed
 * @param chunks chunks in the built-in index
 * @param embedded how many of them have a vector for the current model (the rest wait for the backfill)
 * @param endpointUrl the company's own embedding service, used in place of its API Keys; null when none is saved
 * @param endpointModel the model asked of that service
 * @param builtin whether the vectors come from the model that ships with the program (no service and no key set up)
 */
public record KnowledgeEmbeddingDto(boolean configured, String model, String chosen, String defaultModel,
                                    List<String> models, boolean textIndexed, long chunks, long embedded,
                                    String endpointUrl, String endpointModel, boolean builtin) {

    /** A save: the chosen model; null or blank goes back to the default. */
    public record Set(String model) {
    }

    /**
     * A save of the company's own embedding service: a blank url or model goes back to the company's API Keys.
     *
     * @param key the API key, encrypted before it is stored; blank keeps the saved one while the url stays the same
     */
    public record SetEndpoint(String url, String model, String key) {
    }
}
