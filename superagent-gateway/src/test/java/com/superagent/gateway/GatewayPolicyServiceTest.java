package com.superagent.gateway;

import com.superagent.core.gateway.GatewayPolicy;
import com.superagent.core.gateway.GatewayReportMode;
import com.superagent.core.settings.SystemSettingStore;
import com.superagent.core.tenant.TenantContext;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class GatewayPolicyServiceTest {

    @Test
    void defaultsWhenUnset() {
        GatewayPolicyService svc = new GatewayPolicyService(new MemStore());
        TenantContext.run("co1", () -> {
            assertThat(svc.get()).isEqualTo(GatewayPolicy.defaults());
            assertThat(svc.get().reportMode()).isEqualTo(GatewayReportMode.LEGACY);
            assertThat(svc.get().managedClis()).isEmpty();
        });
    }

    @Test
    void envManagedClisUsedUntilCompanySaves() {
        GatewayPolicyService svc = new GatewayPolicyService(new MemStore(), "deepseek");
        TenantContext.run("co1", () -> {
            assertThat(svc.get().managedClis()).containsExactly("deepseek");
            assertThat(svc.managed("DeepSeek")).isTrue();
            assertThat(svc.managed("codex")).isFalse();

            GatewayPolicy saved = svc.update(null, List.of("DeepSeek", "deepseek"));
            assertThat(saved.managedClis()).containsExactly("deepseek");
        });
    }

    @Test
    void onlyAnthropicAndOpenAiProtocolClisAreManagedEligible() {
        String all = "deepseek,claude,glm,codex,kimi,qwen,grok";
        GatewayPolicyService envAll = new GatewayPolicyService(new MemStore(), all);
        TenantContext.run("co1", () -> assertThat(envAll.get().managedClis())
                .containsExactly("deepseek", "claude", "glm", "codex", "kimi", "qwen", "grok"));

        assertThatThrownBy(() -> new GatewayPolicyService(new MemStore(), "deepseek,gemini"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("gemini");
        GatewayPolicyService svc = new GatewayPolicyService(new MemStore());
        TenantContext.run("co1", () -> {
            for (String other : List.of("codebuddy", "gemini", "minimax", "qoder")) {
                assertThatThrownBy(() -> svc.update(null, List.of(other)))
                        .isInstanceOf(IllegalArgumentException.class)
                        .hasMessageContaining("managed-eligible");
            }
            assertThat(svc.get().managedClis()).isEmpty();
        });
    }

    @Test
    void storedManagedCliNoLongerEligibleIsDroppedOnRead() {
        MemStore store = new MemStore();
        store.put(GatewayPolicyService.MANAGED_CLIS, "gemini,deepseek");
        GatewayPolicyService svc = new GatewayPolicyService(store);
        TenantContext.run("co1", () -> assertThat(svc.get().managedClis()).containsExactly("deepseek"));
    }

    @Test
    void emptyManagedClisPersistsAndMeansNone() {
        GatewayPolicyService svc = new GatewayPolicyService(new MemStore(), "deepseek");
        TenantContext.run("co1", () -> {
            assertThat(svc.managed("deepseek")).isTrue();
            svc.update(null, List.of());
            assertThat(svc.get().managedClis()).isEmpty();
            assertThat(svc.managed("deepseek")).isFalse();
        });
    }

    @Test
    void updatePersistsReportModeAndManagedClis() {
        MemStore store = new MemStore();
        GatewayPolicyService svc = new GatewayPolicyService(store);
        TenantContext.run("co1", () -> {
            GatewayPolicy updated = svc.update(GatewayReportMode.SHADOW, List.of("deepseek", "claude"));
            assertThat(updated.reportMode()).isEqualTo(GatewayReportMode.SHADOW);
            assertThat(updated.managedClis()).containsExactly("deepseek", "claude");
            assertThat(svc.get()).isEqualTo(updated);

            assertThat(svc.update(GatewayReportMode.GATEWAY_PRIMARY, null).reportMode())
                    .isEqualTo(GatewayReportMode.GATEWAY_PRIMARY);
            assertThat(store.all()).containsEntry(GatewayPolicyService.MANAGED_CLIS, "deepseek,claude");
            assertThatThrownBy(() -> svc.update(GatewayReportMode.SHADOW, List.of("not-a-cli")))
                    .isInstanceOf(IllegalArgumentException.class);
            // Invalid list must not leave a half-applied report mode.
            assertThat(svc.get().reportMode()).isEqualTo(GatewayReportMode.GATEWAY_PRIMARY);
        });
    }

    @Test
    void partialUpdateDoesNotMaterializeInheritedManagedClis() {
        TenantStore store = new TenantStore();
        GatewayPolicyService svc = new GatewayPolicyService(store, "deepseek");

        TenantContext.run("co-a", () -> {
            assertThat(svc.managedClisInherited()).isTrue();
            assertThat(svc.get().managedClis()).containsExactly("deepseek");

            // {} / both null — no store write; stay inherited.
            assertThat(svc.update(null, null).managedClis()).containsExactly("deepseek");
            assertThat(svc.managedClisInherited()).isTrue();
            assertThat(store.all()).doesNotContainKey(GatewayPolicyService.MANAGED_CLIS);

            // Explicit null managedClis — same as omit; still inherits.
            assertThat(svc.update(null, null).managedClis()).containsExactly("deepseek");
            assertThat(svc.managedClisInherited()).isTrue();
        });

        // New deploy default while A never saved → A sees the new default.
        GatewayPolicyService redeployed = new GatewayPolicyService(store, "claude,codex");
        TenantContext.run("co-a", () -> {
            assertThat(redeployed.managedClisInherited()).isTrue();
            assertThat(redeployed.get().managedClis()).containsExactly("claude", "codex");
        });

        // Explicit empty — A off; B still inherits.
        TenantContext.run("co-a", () -> {
            redeployed.update(null, List.of());
            assertThat(redeployed.managedClisInherited()).isFalse();
            assertThat(redeployed.get().managedClis()).isEmpty();
        });
        TenantContext.run("co-b", () -> {
            assertThat(redeployed.managedClisInherited()).isTrue();
            assertThat(redeployed.get().managedClis()).containsExactly("claude", "codex");
        });

        // Explicit list equal to a default still pins the company (no longer inherited).
        TenantContext.run("co-c", () -> {
            GatewayPolicyService pin = new GatewayPolicyService(store, "deepseek");
            assertThat(pin.managedClisInherited()).isTrue();
            pin.update(null, List.of("deepseek"));
            assertThat(pin.managedClisInherited()).isFalse();
            assertThat(pin.get().managedClis()).containsExactly("deepseek");
        });
        GatewayPolicyService afterDefaultChange = new GatewayPolicyService(store, "claude");
        TenantContext.run("co-c", () -> {
            assertThat(afterDefaultChange.managedClisInherited()).isFalse();
            assertThat(afterDefaultChange.get().managedClis()).containsExactly("deepseek");
        });

        // Already explicitly off + empty update keeps off.
        TenantContext.run("co-a", () -> {
            assertThat(redeployed.managedClisInherited()).isFalse();
            assertThat(redeployed.get().managedClis()).isEmpty();
            redeployed.update(null, null);
            assertThat(redeployed.managedClisInherited()).isFalse();
            assertThat(redeployed.get().managedClis()).isEmpty();
            assertThat(store.all()).containsKey(GatewayPolicyService.MANAGED_CLIS);
            assertThat(store.all().get(GatewayPolicyService.MANAGED_CLIS)).isEmpty();
        });
    }

    /** Keeps blank values so "saved empty managed-clis" differs from "never set". */
    static final class MemStore implements SystemSettingStore {
        private final Map<String, String> map = new ConcurrentHashMap<>();

        @Override
        public Map<String, String> all() {
            return Map.copyOf(map);
        }

        @Override
        public void put(String key, String value) {
            map.put(key, value == null ? "" : value);
        }
    }

    /** One map per company_id from {@link TenantContext}. */
    static final class TenantStore implements SystemSettingStore {
        private final Map<String, Map<String, String>> byCompany = new ConcurrentHashMap<>();

        @Override
        public Map<String, String> all() {
            return Map.copyOf(byCompany.computeIfAbsent(TenantContext.require(), c -> new ConcurrentHashMap<>()));
        }

        @Override
        public void put(String key, String value) {
            byCompany.computeIfAbsent(TenantContext.require(), c -> new ConcurrentHashMap<>())
                    .put(key, value == null ? "" : value);
        }
    }
}
