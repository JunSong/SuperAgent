package com.superagent.cost;

import com.superagent.api.apikey.ApiKeyDto;
import com.superagent.api.provider.ModelPricesDto;
import com.superagent.core.settings.SystemSettingStore;
import com.superagent.core.tenant.TenantContext;
import com.superagent.platform.provider.ProviderService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** What each model that can run costs: the directory's price, or the admin's; and whether tasks may use it. */
class ModelPriceServiceTest {

    private final Map<String, String> rows = new HashMap<>();
    /** The recorded available models: what the enabled API keys list. */
    private final List<ApiKeyDto.Discovered> available = new ArrayList<>();
    private final ModelPriceService prices;

    ModelPriceServiceTest() {
        ProviderService providers = mock(ProviderService.class);
        when(providers.localLogins()).thenReturn(List.of());
        when(providers.installed(anyString())).thenReturn(true);
        com.superagent.platform.apikey.ApiKeyService apiKeys = mock(com.superagent.platform.apikey.ApiKeyService.class);
        when(apiKeys.discover()).thenAnswer(inv -> new ArrayList<>(available));
        SystemSettingStore store = new SystemSettingStore() {
            @Override public Map<String, String> all() { return new HashMap<>(rows); }
            // As the JDBC store does: unset is kept as a blank value, not a missing row.
            @Override public void put(String key, String value) { rows.put(key, value == null ? "" : value); }
        };
        prices = new ModelPriceService(null, providers, store, "http://unused", 600);
        prices.setApiKeys(apiKeys);
    }

    /** The keys list these models (each on the key named "key"). */
    private void keysList(String... ids) {
        for (String id : ids) {
            available.add(new ApiKeyDto.Discovered(id, "claude", "openai", "ok", "key", null));
        }
    }

    @BeforeEach
    void inCompany() {
        TenantContext.set("acme");
    }

    @AfterEach
    void leaveCompany() {
        TenantContext.clear();
    }

    @Test
    void listsWhatCanRunCheapestFirstWithTheAdminsPricesAndTaskSwitch() throws Exception {
        keysList("strong", "mid", "fast", "unpriced");
        prices.useCatalog(ModelCatalog.parse(new ByteArrayInputStream("""
                {"openai":{"models":{
                  "strong":{"cost":{"input":10,"output":50,"cache_read":1},"release_date":"2026-09-04"},
                  "mid":{"cost":{"input":1,"output":5},"release_date":"2026-10-26"},
                  "fast":{"cost":{"input":0.1,"output":0.5},"release_date":"2026-09-22"}}}}
                """.getBytes(StandardCharsets.UTF_8))));

        assertThat(prices.candidates()).extracting(ModelPriceService.Candidate::id).containsExactly("fast", "mid", "strong", "unpriced");
        assertThat(prices.cheapest()).map(c -> c.model()).contains("fast");
        assertThat(prices.price("strong")).map(ModelPriceService.Price::cacheRead).contains(1.0);

        // A relay bills its own price: the admin's wins, and clearing it goes back to the list.
        prices.setPrice("strong", 2.0, 8.0, null, null);
        assertThat(prices.price("strong")).map(ModelPriceService.Price::input).contains(2.0);
        assertThat(prices.overview().models()).filteredOn(m -> m.id().equals("strong")).singleElement()
                .satisfies(m -> assertThat(m.manual()).isTrue());
        prices.setPrice("strong", null, null, null, null);
        assertThat(prices.price("strong")).map(ModelPriceService.Price::input).contains(10.0);

        // Kept out of tasks: still listed, marked off.
        prices.setForTasks("mid", false);
        assertThat(prices.candidates()).filteredOn(c -> !c.forTasks()).extracting(ModelPriceService.Candidate::id).containsExactly("mid");
    }

    @Test
    void peopleUseOnlyTheModelsOnTheCompanysListAndSwitchedOn() {
        keysList("a", "b", "c");
        // Never set up: everything that can run is offered, as before; opening the list writes that down.
        assertThat(prices.candidates()).extracting(ModelPriceService.Candidate::id).containsExactlyInAnyOrder("a", "b", "c");
        assertThat(prices.overview().models()).extracting(m -> m.id()).containsExactlyInAnyOrder("a", "b", "c");

        prices.removeModel("c");
        prices.setEnabled("b", false);
        assertThat(prices.candidates()).extracting(ModelPriceService.Candidate::id).containsExactly("a");
        var view = prices.overview();
        assertThat(view.addable()).extracting(m -> m.id()).containsExactly("c");
        assertThat(view.models()).filteredOn(m -> m.id().equals("b")).singleElement().satisfies(m -> assertThat(m.enabled()).isFalse());

        prices.addModel("c", "advanced");
        assertThat(prices.candidates()).filteredOn(c -> c.id().equals("c")).singleElement()
                .satisfies(c -> assertThat(c.tier()).isEqualTo("advanced"));

        // A listed model that is no longer available stays on the list, marked so, and isn't used.
        available.removeIf(m -> m.id().equals("a"));
        assertThat(prices.overview().models()).filteredOn(m -> m.id().equals("a")).singleElement()
                .satisfies(m -> assertThat(m.available()).isFalse());
        assertThat(prices.candidates()).extracting(ModelPriceService.Candidate::id).containsExactly("c");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> prices.addModel("gone", null))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void aKeyChangeOnlyChangesAvailabilityAndNeverDropsTheEnabledList() {
        keysList("shared", "only-one");
        prices.addModel("shared", null);
        prices.addModel("only-one", null);
        assertThat(prices.candidates()).extracting(ModelPriceService.Candidate::id)
                .containsExactlyInAnyOrder("shared", "only-one");

        // The key that listed only-one is removed: it stays on the enabled list, shown unavailable, and is not used.
        available.removeIf(m -> m.id().equals("only-one"));
        assertThat(prices.overview().models()).extracting(ModelPricesDto.Model::id).contains("only-one");
        assertThat(prices.overview().models()).filteredOn(m -> m.id().equals("only-one")).singleElement()
                .satisfies(m -> {
                    assertThat(m.available()).isFalse();
                    assertThat(m.enabled()).isTrue();
                });
        assertThat(prices.candidates()).extracting(ModelPriceService.Candidate::id).containsExactly("shared");
        assertThat(prices.overview().addable()).isEmpty();

        // A key lists it again: it is available again without anyone touching the list.
        keysList("only-one");
        assertThat(prices.overview().models()).filteredOn(m -> m.id().equals("only-one")).singleElement()
                .satisfies(m -> assertThat(m.available()).isTrue());
        assertThat(prices.candidates()).extracting(ModelPriceService.Candidate::id)
                .containsExactlyInAnyOrder("shared", "only-one");
    }

    @Test
    void modelsComeFromTheKeysAvailableListWithTheirKeyNames() {
        available.add(new ApiKeyDto.Discovered("shared", "codex", "openai", "ok", "first", null));
        available.add(new ApiKeyDto.Discovered("shared", "codex", "openai", "ok", "second", null));
        prices.addModel("shared", null);

        assertThat(prices.overview().models()).singleElement().satisfies(m -> {
            assertThat(m.id()).isEqualTo("shared");
            assertThat(m.available()).isTrue();
            assertThat(m.keys()).containsExactly("first", "second");
            assertThat(m.cli()).isEqualTo("codex");
        });
    }

    @Test
    void conversationsLeaveABrokenDefaultForTheBackupThenTheStrongestAndComeBack() throws Exception {
        keysList("strong", "mid", "fast");
        prices.useCatalog(ModelCatalog.parse(new ByteArrayInputStream("""
                {"openai":{"models":{"strong":{"cost":{"input":10,"output":50}},"mid":{"cost":{"input":1,"output":5}},
                  "fast":{"cost":{"input":0.1,"output":0.5}}}}}
                """.getBytes(StandardCharsets.UTF_8))));
        com.superagent.platform.settings.SettingsService settings = mock(com.superagent.platform.settings.SettingsService.class);
        when(settings.agentDefaultModel()).thenReturn("mid");
        when(settings.backupModels()).thenReturn(List.of("fast"));
        prices.setSettings(settings);
        List<Object> told = new ArrayList<>();
        prices.setEvents(told::add);

        assertThat(prices.chatModels()).containsExactly("mid", "fast", "strong");
        assertThat(told).isEmpty();

        prices.reportFailure("mid", "API Error: 503");
        assertThat(prices.chatModels()).containsExactly("fast", "strong"); // the backup first, then the strongest
        prices.chatModels();
        assertThat(told).singleElement().satisfies(e -> {
            var d = (com.superagent.core.notice.NoticeEvents.DefaultModelChanged) e;
            assertThat(d.down()).isTrue();
            assertThat(d.inUse()).isEqualTo("fast");
            assertThat(d.reason()).contains("503");
        }); // told once, not on every turn
        // Another company's runs of the same model are its own: acme's failure doesn't move them.
        assertThat(TenantContext.call("globex", prices::chatModels).get(0)).isEqualTo("mid");
        assertThat(told).hasSize(1);

        // Its time out is up: the default is tried again, and the admins hear it's back.
        prices.forgetFailures();
        assertThat(prices.chatModels().get(0)).isEqualTo("mid");
        assertThat(told).hasSize(2);
        assertThat(((com.superagent.core.notice.NoticeEvents.DefaultModelChanged) told.get(1)).down()).isFalse();

        // None set: the standard tier first, then up, then down; the dearest model isn't the first pick.
        when(settings.agentDefaultModel()).thenReturn(null);
        assertThat(prices.chatModels()).containsExactly("mid", "strong", "fast");
    }

    @Test
    void anAdminCanPickTheRecommendedModelInATier() throws Exception {
        keysList("cheap", "dear");
        prices.useCatalog(ModelCatalog.parse(new ByteArrayInputStream("""
                {"openai":{"models":{"cheap":{"cost":{"input":1,"output":2}},"dear":{"cost":{"input":10,"output":20}}}}}
                """.getBytes(StandardCharsets.UTF_8))));
        prices.addModel("cheap", null);
        prices.addModel("dear", null);
        prices.setTier("cheap", "basic");
        prices.setTier("dear", "basic");

        assertThat(recommendedIn("basic")).isEqualTo("cheap"); // automatic: the cheapest usable one
        prices.setRecommended("dear", true);
        assertThat(recommendedIn("basic")).isEqualTo("dear");
        assertThat(prices.overview().models()).filteredOn(m -> m.id().equals("dear")).singleElement()
                .satisfies(m -> assertThat(m.recommendedManual()).isTrue());
        prices.setRecommended("dear", false);
        assertThat(recommendedIn("basic")).isEqualTo("cheap"); // back to automatic
    }

    private String recommendedIn(String tier) {
        return prices.overview().models().stream()
                .filter(m -> tier.equals(m.tier()) && m.recommended())
                .map(com.superagent.api.provider.ModelPricesDto.Model::id)
                .findFirst().orElse(null);
    }

    @Test
    void embeddingModelsAreTheOnesTheKeysListAsEmbeddingModels() {
        keysList("gpt-big", "text-embedding-v4", "text-embedding-3-small", "bge-m3");
        assertThat(prices.embeddingModels()).containsExactly("text-embedding-3-small", "text-embedding-v4");
    }
    @Test
    void gatewayAliasesUseClearlyMarkedReferencePricesOnlyForMatchingFamilyAndVersion() {
        prices.setPrice("claude-opus-5-5", 4.0, 20.0, null, null);
        assertThat(prices.price("MaaS_Cl_Opus_5.5_20260922_ULT")).get()
                .satisfies(p -> { assertThat(p.input()).isEqualTo(4.0); assertThat(p.source()).isEqualTo("reference:claude-opus-5-5"); });
        assertThat(prices.price("MaaS_Cl_Opus_99.9_unknown")).isEmpty();
        prices.setPrice("MaaS_Cl_Opus_5.5_20260922_ULT", 8.0, 30.0, null, null);
        assertThat(prices.price("MaaS_Cl_Opus_5.5_20260922_ULT")).get()
                .satisfies(p -> { assertThat(p.input()).isEqualTo(8.0); assertThat(p.source()).doesNotStartWith("reference:"); });
    }

}
