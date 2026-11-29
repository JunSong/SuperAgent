package com.superagent.api.provider;

import java.time.Instant;
import java.util.List;

/**
 * The company's model list, for the admin: what each costs, its tier, whether it can run now ({@code available}) and
 * whether it's switched on ({@code enabled}); {@code addable}: models that can run but aren't on the list. Prices are USD
 * per million tokens; null when nobody knows them. {@code manual}: the admin set the prices; {@code forTasks}: tasks may
 * run on it; {@code tier}: basic / standard / advanced, {@code autoTier} what its price gives it, {@code tierManual}
 * whether the admin set it instead.
 */
public record ModelPricesDto(List<Model> models, List<Model> addable, Instant pricesReadAt, String pricesError) {
    public record Model(String id, String cli, Double input, Double output, Double cacheRead, Double cacheWrite,
                        String released, String source, boolean manual, boolean forTasks, boolean available, String tier,
                        String autoTier, boolean tierManual, boolean enabled) {
    }
    /** Adding a model to the list; {@code tier} null leaves it to its price. */
    public record Add(String tier) {
    }
    public record SetEnabled(boolean enabled) {
    }
    /** A price set by hand; null input or output goes back to the list price. */
    public record SetPrice(Double input, Double output, Double cacheRead, Double cacheWrite) {
    }
    public record SetForTasks(boolean forTasks) {
    }
    /** A tier set by hand; null goes back to the one its price gives it. */
    public record SetTier(String tier) {
    }
}
