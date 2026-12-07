package com.superagent.api.provider;

import java.util.List;

/**
 * The models a chat may be switched to, for the composer's picker: every model that can run now, by tier.
 * {@code defaultModel}: what a chat runs on when nobody picks (the admin's default, or its stand-in).
 */
public record ChatModelsDto(String defaultModel, List<Model> models) {

    /**
     * A model id {@code local:<cli>} (tier {@link #OWN_COMPUTER}): that CLI on the sender's own computer, on its own
     * sign-in and default model; {@code local:<cli>/<model>}: one of the models its account there lists. The company
     * needn't have a key for it.
     */
    public static final String LOCAL_PREFIX = "local:";
    public static final String OWN_COMPUTER = "own_computer";

    /** The CLI of a {@code local:} id; null for any other model. */
    public static String localCli(String id) {
        if (id == null || !id.startsWith(LOCAL_PREFIX)) {
            return null;
        }
        String rest = id.substring(LOCAL_PREFIX.length());
        int slash = rest.indexOf('/');
        return slash < 0 ? rest : rest.substring(0, slash);
    }

    /** The model a {@code local:<cli>/<model>} id names; null for the CLI's own default, or any other model. */
    public static String localModel(String id) {
        String cli = localCli(id);
        if (cli == null || id.length() == LOCAL_PREFIX.length() + cli.length()) {
            return null;
        }
        String model = id.substring(LOCAL_PREFIX.length() + cli.length() + 1);
        return model.isBlank() ? null : model;
    }

    /** These models, and then {@code more}. */
    public ChatModelsDto with(List<Model> more) {
        if (more.isEmpty()) {
            return this;
        }
        List<Model> all = new java.util.ArrayList<>(models);
        all.addAll(more);
        return new ChatModelsDto(defaultModel, List.copyOf(all));
    }

    /**
     * {@code vendor}: who makes it (anthropic, openai, …); {@code tier}: basic / standard / advanced; {@code efforts}:
     * the reasoning levels a chat on it may ask for, weakest first (empty: its CLI takes none).
     */
    public record Model(String id, String cli, String vendor, String tier, Double input, Double output,
                        List<String> efforts) {
    }
}
