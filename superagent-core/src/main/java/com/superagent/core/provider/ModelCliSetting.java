package com.superagent.core.provider;

/**
 * The per-model "Runs on" override: the CLI that runs a model instead of the one its vendor owns. Stored as a
 * company setting, so the model list, the background checks and a run all read the same answer. A gateway may serve
 * a vendor's model over the other protocol (deepseek-r1 over OpenAI chat, say), and then only a manual or learned
 * override can run it.
 */
public final class ModelCliSetting {

    public static final String KEY_PREFIX = "cost.cli.";

    private ModelCliSetting() {
    }

    public static String key(String modelId) {
        return KEY_PREFIX + modelId;
    }
}
