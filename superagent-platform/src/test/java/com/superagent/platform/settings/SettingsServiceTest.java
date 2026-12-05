package com.superagent.platform.settings;

import com.superagent.api.settings.SystemSettingsDto;
import com.superagent.core.settings.SystemSettingStore;
import com.superagent.platform.provider.ProviderService;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SettingsServiceTest {

    private static final class InMemoryStore implements SystemSettingStore {
        private final Map<String, String> rows = new LinkedHashMap<>();
        @Override public Map<String, String> all() { return new LinkedHashMap<>(rows); }
        @Override public void put(String key, String value) { rows.put(key, value == null ? "" : value); }
    }

    /** Provider double: only the given models passed the inference check, under codex if prefixed "gpt". */
    private static final class FakeProviders extends ProviderService {
        private final Set<String> healthy;
        FakeProviders(String... healthy) { super(null, null, null, null, null, null); this.healthy = Set.of(healthy); }
        @Override public Optional<String> cliFor(String modelId) {
            return healthy.contains(modelId)
                    ? Optional.of(modelId.startsWith("gpt") ? "codex" : "claude") : Optional.empty();
        }
    }

    private final InMemoryStore store = new InMemoryStore();
    private final SettingsService service = new SettingsService(store, new FakeProviders("claude-opus-5-5", "gpt-5.5"));

    @Test
    void unsetByDefault() {
        assertThat(service.get().agentDefaultModel()).isNull();
        assertThat(service.agentDefaultModel()).isNull();
    }

    @Test
    void savesTrimmedValuesAndBlankClearsThem() {
        assertThat(service.update("admin", new SystemSettingsDto("  claude-opus-5-5 ", null, null)).agentDefaultModel())
                .isEqualTo("claude-opus-5-5");
        assertThat(service.agentDefaultModel()).isEqualTo("claude-opus-5-5");
        assertThat(service.update("admin", new SystemSettingsDto("gpt-5.5", null, null)).agentDefaultModel()).isEqualTo("gpt-5.5");

        assertThat(service.update("admin", new SystemSettingsDto(" ", null, null)).agentDefaultModel()).isNull();
        assertThat(service.update("admin", new SystemSettingsDto(null, " 超级智能科技有限公司 ", "超智"))).satisfies(d -> {
            assertThat(d.companyName()).isEqualTo("超级智能科技有限公司");
            assertThat(d.companyShortName()).isEqualTo("超智");
        });
        assertThat(service.agentDefaultModel()).isNull();
    }

    @Test
    void aFieldLeftOutKeepsItsValueAndAnEmptyStringClearsIt() {
        service.update("admin", new SystemSettingsDto("gpt-5.5", "甲公司", "甲"));

        assertThat(service.update("admin", new SystemSettingsDto(null, null, null))).satisfies(d -> {
            assertThat(d.agentDefaultModel()).isEqualTo("gpt-5.5");
            assertThat(d.companyName()).isEqualTo("甲公司");
            assertThat(d.companyShortName()).isEqualTo("甲");
        });
        assertThat(service.update("admin", new SystemSettingsDto("", "", ""))).satisfies(d -> {
            assertThat(d.agentDefaultModel()).isNull();
            assertThat(d.companyName()).isNull();
            assertThat(d.companyShortName()).isNull();
        });
    }

    @Test
    void rejectsAModelThatCannotInfer() {
        assertThatThrownBy(() -> service.update("admin", new SystemSettingsDto("claude-listed-only", null, null)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(service.agentDefaultModel()).isNull();

        // A saved default that has since failed its check doesn't stop the other settings being saved.
        store.put(SettingsService.AGENT_DEFAULT_MODEL, "claude-gone");
        assertThat(service.update("admin", new SystemSettingsDto("claude-gone", "OKG", null)).companyName()).isEqualTo("OKG");
    }

    @Test
    void thePublicAddressIsCheckedTidiedAndKeptUnlessChanged() {
        assertThat(service.publicUrl()).isNull();
        assertThat(service.update("admin", new SystemSettingsDto(null, null, null, " https://ai.example.com/ ")).publicUrl())
                .isEqualTo("https://ai.example.com");
        assertThat(service.update("admin", new SystemSettingsDto(null, "OKG", null)).publicUrl()).isEqualTo("https://ai.example.com");
        for (String bad : new String[]{"ai.example.com", "ftp://ai.example.com", "https://ai.example.com/?a=1", "https://"}) {
            assertThatThrownBy(() -> service.update("admin", new SystemSettingsDto(null, null, null, bad)))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        assertThat(service.update("admin", new SystemSettingsDto(null, null, null, "")).publicUrl()).isNull();
    }

    @Test
    void fixedTaskModelsNeedAtLeastOneAndOnlyCountWhileOn() {
        SystemSettingsDto none = new SystemSettingsDto(null, "OKG", null, null, null, true, java.util.List.of(), null, null, null, null, null, null);
        assertThatThrownBy(() -> service.update("admin", none)).hasMessageContaining("至少要选一个模型");
        assertThat(service.get().companyName()).isNull(); // refused before anything was written

        service.update("admin", new SystemSettingsDto(null, null, null, null, null, true,
                java.util.List.of(" gpt-5.5 ", "claude-opus-5-5", "gpt-5.5"), null, null, null, null, null, null));
        assertThat(service.taskFixedModels()).containsExactly("gpt-5.5", "claude-opus-5-5");

        // Off: tasks pick freely again, but the list is kept for turning it back on.
        SystemSettingsDto off = service.update("admin", new SystemSettingsDto(null, null, null, null, null, false, null, null, null, null, null, null, null));
        assertThat(service.taskFixedModels()).isEmpty();
        assertThat(off.taskFixedModelsOn()).isFalse();
        assertThat(off.taskFixedModels()).containsExactly("gpt-5.5", "claude-opus-5-5");
    }

    @Test
    void theMonthlyQuotaAndTheToolCallLimitKeepZeroAsNoLimit() {
        assertThat(service.userMonthlyQuotaUsd()).isEqualTo(500); // until an admin sets another; 0 is kept as "no limit"
        service.update("admin", new SystemSettingsDto(null, "OKG", null, null, null, null, null, null, null, null, null, 0.0, null));
        assertThat(service.userMonthlyQuotaUsd()).isZero();

        assertThat(service.chatTurnMaxToolCalls()).isEqualTo(60);
        service.update("admin", new SystemSettingsDto(null, "OKG", null, null, null, null, null, null, null, null, 0, null, null));
        assertThat(service.get().chatTurnMaxToolCalls()).isZero(); // no limit
        assertThatThrownBy(() -> service.update("admin", new SystemSettingsDto(null, "OKG", null, null, null, null, null, null, null,
                null, 3, null, null))).hasMessageContaining("工具调用上限");
    }

    @Test
    void theDocumentStandardIsOnByDefaultAndCanBeSwitchedOffOrPointedAtAnotherSkill() {
        assertThat(service.get().docStyleOn()).isTrue();
        assertThat(service.get().docStyleSkill()).isNull();
        service.update("admin", new SystemSettingsDto(null, null, null, null, null, null, null, null, false, "另一套规范", null, null, null));
        assertThat(service.get().docStyleOn()).isFalse();
        assertThat(service.get().docStyleSkill()).isEqualTo("另一套规范");
        service.update("admin", new SystemSettingsDto("claude-opus-5-5", null, null)); // a save without the fields keeps them
        assertThat(service.get().docStyleOn()).isFalse();
    }

    @Test
    void usageAmountsAreShownInUsdUntilCnyIsChosenWithAPositiveRate() {
        assertThat(service.get().displayCurrency()).isEqualTo("USD");
        assertThat(service.get().cnyExchangeRate()).isEqualByComparingTo("7.2");
        service.update("admin", currency("cny", new java.math.BigDecimal("7.10")));
        assertThat(service.displayCurrency()).isEqualTo("CNY");
        assertThat(service.cnyExchangeRate()).isEqualByComparingTo("7.1");
        assertThatThrownBy(() -> service.update("admin", currency(null, java.math.BigDecimal.ZERO))).hasMessageContaining("汇率");
        assertThatThrownBy(() -> service.update("admin", currency("EUR", null))).hasMessageContaining("USD 或 CNY");
        service.update("admin", new SystemSettingsDto("claude-opus-5-5", null, null)); // a save without the fields keeps them
        assertThat(service.displayCurrency()).isEqualTo("CNY");
    }

    private static SystemSettingsDto currency(String code, java.math.BigDecimal rate) {
        return new SystemSettingsDto(null, null, null, null, null, null, null, null, null, null, null, null, null, code, rate);
    }
}
