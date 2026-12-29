package com.superagent.platform.provider;

import com.superagent.api.provider.ProviderModelDto;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** Verifies the Doubao catalogue parsing against output captured from {@code doubao model list --json} (2.42.1). */
class DoubaoModelListTest {

    /** The captured run: Auto is the account default, each model carries its own effort levels. */
    @Test
    void readsTheCapturedCatalogue() throws IOException {
        String captured = "{\"type\":\"result\",\"subtype\":\"success\",\"is_error\":false,\"result\":{\"type\":\"model_list\",\"models\":"
                + "[{\"id\":\"9\",\"name\":\"Auto\",\"is_default\":true,\"efforts\":[\"low\",\"medium\",\"high\"],\"default_effort\":\"medium\"},"
                + "{\"id\":\"seed-2-2-preview\",\"name\":\"豆包 2.2 Turbo\",\"is_default\":false,\"efforts\":[\"low\",\"medium\",\"high\"],\"default_effort\":\"high\"},"
                + "{\"id\":\"person-deepseek-v4-1-flash-261017\",\"name\":\"DeepSeek V4.1 Flash\",\"is_default\":false,"
                + "\"efforts\":[\"low\",\"medium\",\"high\",\"xhigh\",\"max\"],\"default_effort\":\"high\"}]}}";
        List<ProviderModelDto> models = ProviderModelFetcher.doubaoModels(captured);
        assertThat(models).extracting(ProviderModelDto::id)
                .containsExactly("9", "seed-2-2-preview", "person-deepseek-v4-1-flash-261017");
        assertThat(models.get(0).displayName()).isEqualTo("Auto");
        assertThat(models.get(0).defaultEffort()).isEqualTo("medium");
        assertThat(models.get(2).efforts()).containsExactly("low", "medium", "high", "xhigh", "max");
        assertThat(models.get(2).effortSource()).isEqualTo("model"); // the levels came from the model's own entry
    }

    /** A redirected capture can carry a BOM; a model without an id is skipped rather than offered. */
    @Test
    void toleratesBomAndSkipsIdlessEntries() throws IOException {
        String withBom = "﻿" + "{\"result\":{\"models\":[{\"name\":\"no id\"},{\"id\":\"seed-lite-7b\",\"efforts\":[]}]}}";
        List<ProviderModelDto> models = ProviderModelFetcher.doubaoModels(withBom);
        assertThat(models).singleElement().satisfies(m -> {
            assertThat(m.id()).isEqualTo("seed-lite-7b");
            assertThat(m.efforts()).isEmpty();
            assertThat(m.defaultEffort()).isNull();
        });
    }
}
