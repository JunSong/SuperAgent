package com.superagent.cost;

import com.superagent.api.provider.ProviderModelDto;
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
    private final List<ProviderModelDto> running = new ArrayList<>();
    private final ModelPriceService prices;

    private final ProviderService providers;

    ModelPriceServiceTest() {
        providers = mock(ProviderService.class);
        when(providers.storedModels(anyString())).thenReturn(List.of());
        when(providers.storedModels("claude")).thenReturn(running);
        when(providers.cliFor(any())).thenReturn(Optional.of("claude"));
        when(providers.canAuthenticate(anyString())).thenReturn(true);
        SystemSettingStore store = new SystemSettingStore() {
            @Override public Map<String, String> all() { return new HashMap<>(rows); }
            @Override public void put(String key, String value) { if (value == null) rows.remove(key); else rows.put(key, value); }
        };
        prices = new ModelPriceService(null, providers, store, "http://unused", 600);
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
        for (String id : List.of("strong", "mid", "fast", "unpriced")) {
            running.add(new ProviderModelDto(id, id, List.of(), null, "none", null, true).withInference("ok", null, null));
        }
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
        for (String id : List.of("a", "b", "c")) {
            running.add(new ProviderModelDto(id, id, List.of(), null, "none", null, true).withInference("ok", null, null));
        }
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

        // A listed model that can't run any more stays on the list, marked so, and isn't used.
        running.removeIf(m -> m.id().equals("a"));
        assertThat(prices.overview().models()).filteredOn(m -> m.id().equals("a")).singleElement()
                .satisfies(m -> assertThat(m.available()).isFalse());
        assertThat(prices.candidates()).extracting(ModelPriceService.Candidate::id).containsExactly("c");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> prices.addModel("gone", null))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void conversationsLeaveABrokenDefaultForTheBackupThenTheStrongestAndComeBack() throws Exception {
        for (String id : List.of("strong", "mid", "fast")) {
            running.add(new ProviderModelDto(id, id, List.of(), null, "none", null, true).withInference("ok", null, null));
        }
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
    void oneFailureNeverEmptiesChatWhileSomethingCanAuthenticate() {
        running.add(new ProviderModelDto("only", "only", List.of(), null, "none", null, true).withInference("ok", null, null));
        com.superagent.platform.settings.SettingsService settings = mock(com.superagent.platform.settings.SettingsService.class);
        when(settings.agentDefaultModel()).thenReturn("only");
        when(settings.backupModels()).thenReturn(List.of());
        prices.setSettings(settings);
        prices.setEvents(e -> { });

        // The only model fails: it is cooling down, yet still tried (not an empty chat for ten minutes).
        prices.reportFailure("only", "API Error: 503");
        assertThat(prices.chatModels()).containsExactly("only");

        // A healthy backup exists: chat moves to it; the cooling default is left out while something is healthy.
        running.add(new ProviderModelDto("spare", "spare", List.of(), null, "none", null, true).withInference("ok", null, null));
        when(settings.backupModels()).thenReturn(List.of("spare"));
        assertThat(prices.chatModels()).containsExactly("spare");

        // Nothing authenticatable: fail closed.
        when(providers.canAuthenticate(anyString())).thenReturn(false);
        assertThat(prices.chatModels()).isEmpty();
    }

    @Test
    void skipsModelsWhoseCliHasNoCompanyAuth() throws Exception {
        for (String id : List.of("gpt-open", "ds-chat")) {
            running.add(new ProviderModelDto(id, id, List.of(), null, "none", null, true).withInference("ok", null, null));
        }
        // Rebind: gpt on codex (no auth), ds on deepseek (auth).
        when(providers.storedModels(anyString())).thenReturn(List.of());
        when(providers.storedModels("codex")).thenReturn(List.of(running.get(0)));
        when(providers.storedModels("deepseek")).thenReturn(List.of(running.get(1)));
        when(providers.cliFor("gpt-open")).thenReturn(Optional.of("codex"));
        when(providers.cliFor("ds-chat")).thenReturn(Optional.of("deepseek"));
        when(providers.canAuthenticate("codex")).thenReturn(false);
        when(providers.canAuthenticate("deepseek")).thenReturn(true);
        when(providers.canAuthenticate("claude")).thenReturn(false);

        prices.useCatalog(ModelCatalog.parse(new ByteArrayInputStream("""
                {"openai":{"models":{"gpt-open":{"cost":{"input":5,"output":15}},"ds-chat":{"cost":{"input":0.3,"output":1}}}}}
                """.getBytes(StandardCharsets.UTF_8))));
        com.superagent.platform.settings.SettingsService settings = mock(com.superagent.platform.settings.SettingsService.class);
        when(settings.agentDefaultModel()).thenReturn("gpt-open"); // admin default has no key
        when(settings.backupModels()).thenReturn(List.of());
        prices.setSettings(settings);

        assertThat(prices.candidates()).extracting(ModelPriceService.Candidate::id).containsExactly("ds-chat");
        assertThat(prices.chatModels()).containsExactly("ds-chat");
        assertThat(prices.cheapest()).map(c -> c.model()).contains("ds-chat");
    }
}
