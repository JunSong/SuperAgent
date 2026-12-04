package com.superagent.gateway;

import com.superagent.core.gateway.ModelRunLease;
import com.superagent.core.settings.SystemSettingStore;
import com.superagent.core.tenant.TenantContext;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Shared tenant store (same shape as JDBC {@code system_setting}): clearing managed CLIs for company A
 * must not affect B. Production admin entry is {@code PUT /api/v1/settings/gateway}
 * ({@code GatewaySettingsController}), which calls {@link GatewayPolicyService#update}.
 */
class GatewayCompanyRollbackTest {

    @Test
    void adminClearForALeavesBManagedOnSharedStore() {
        TenantSettingStore store = new TenantSettingStore();
        GatewayPolicyService policy = new GatewayPolicyService(store, "deepseek,claude");
        ModelRunGrants grants = new ModelRunGrants(policy::managed, "http://gw.example", Clock.systemUTC());

        TenantContext.run("co-a", () -> {
            assertThat(policy.managedClisInherited()).isTrue();
            assertThat(policy.get().managedClis()).containsExactly("deepseek", "claude");
            assertThat(grants.managed("deepseek")).isTrue();
        });
        TenantContext.run("co-b", () -> assertThat(grants.managed("deepseek")).isTrue());

        // A admin clears via the settings gateway service path (empty = off for A only).
        TenantContext.run("co-a", () -> {
            policy.update(null, List.of());
            assertThat(policy.managedClisInherited()).isFalse();
            assertThat(policy.get().managedClis()).isEmpty();
            assertThat(grants.managed("deepseek")).isFalse();
        });

        TenantContext.run("co-b", () -> {
            assertThat(policy.get().managedClis()).containsExactly("deepseek", "claude");
            assertThat(policy.managedClisInherited()).isTrue();
            assertThat(grants.managed("deepseek")).isTrue();
            ModelRunLease lease = grants.issue("t", "run-b", "bob", "deepseek", "deepseek-chat", Duration.ofMinutes(5));
            assertThat(lease.gatewayBaseUrl()).startsWith("http://gw.example/api/v1/gateway/model/");
            assertThat(lease.token()).isNotBlank();
        });

        TenantContext.run("co-a", () -> assertThat(grants.managed("deepseek")).isFalse());
    }

    /** One map per company_id from {@link TenantContext}, like production JDBC settings. */
    static final class TenantSettingStore implements SystemSettingStore {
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
