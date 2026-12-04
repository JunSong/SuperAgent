package com.superagent.web.settings;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.superagent.api.ApiPaths;
import com.superagent.api.gateway.GatewaySettingsDtos;
import com.superagent.core.settings.SystemSettingStore;
import com.superagent.core.tenant.TenantContext;
import com.superagent.gateway.GatewayPolicyService;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Admin entry {@code GET/PUT /api/v1/settings/gateway}: tenant isolation and JSON partial-update mapping.
 * ADMIN-only enforcement is covered by {@link GatewaySettingsSecurityTest}.
 */
class GatewaySettingsControllerTest {

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void putEmptyDisablesGatewayForCallerCompanyOnly() {
        TenantStore store = new TenantStore();
        GatewayPolicyService policy = new GatewayPolicyService(store, "deepseek");
        GatewaySettingsController controller = new GatewaySettingsController(policy);

        TenantContext.run("co-a", () -> {
            var before = controller.get().data();
            assertThat(before.inherited()).isTrue();
            assertThat(before.managedClis()).containsExactly("deepseek");
            assertThat(before.eligibleClis()).containsExactly("deepseek", "claude", "kimi");

            var after = controller.update(new GatewaySettingsDtos.Update(List.of())).data();
            assertThat(after.inherited()).isFalse();
            assertThat(after.managedClis()).isEmpty();
        });

        TenantContext.run("co-b", () -> {
            var peer = controller.get().data();
            assertThat(peer.inherited()).isTrue();
            assertThat(peer.managedClis()).containsExactly("deepseek");
        });
    }

    @Test
    void jsonOmitNullAndEmptyArrayMapToPartialUpdateSemantics() throws Exception {
        TenantStore store = new TenantStore();
        GatewayPolicyService policy = new GatewayPolicyService(store, "deepseek");
        GatewaySettingsController controller = new GatewaySettingsController(policy);

        assertThat(mapper.readValue("{}", GatewaySettingsDtos.Update.class).managedClis()).isNull();
        assertThat(mapper.readValue("{\"managedClis\":null}", GatewaySettingsDtos.Update.class).managedClis()).isNull();
        assertThat(mapper.readValue("{\"managedClis\":[]}", GatewaySettingsDtos.Update.class).managedClis()).isEmpty();

        MockMvc mvc = MockMvcBuilders.standaloneSetup(controller)
                .setMessageConverters(new MappingJackson2HttpMessageConverter(mapper))
                .addFilters(new FixedTenantFilter("co-a"))
                .build();

        mvc.perform(put(ApiPaths.SETTINGS_GATEWAY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isOk());
        TenantContext.run("co-a", () -> {
            assertThat(policy.managedClisInherited()).isTrue();
            assertThat(store.all()).doesNotContainKey("gateway.managed-clis");
            assertThat(policy.get().managedClis()).containsExactly("deepseek");
        });

        mvc.perform(put(ApiPaths.SETTINGS_GATEWAY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"managedClis\":null}"))
                .andExpect(status().isOk());
        TenantContext.run("co-a", () -> assertThat(policy.managedClisInherited()).isTrue());

        mvc.perform(put(ApiPaths.SETTINGS_GATEWAY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"managedClis\":[]}"))
                .andExpect(status().isOk());
        TenantContext.run("co-a", () -> {
            assertThat(policy.managedClisInherited()).isFalse();
            assertThat(policy.get().managedClis()).isEmpty();
        });
    }

    /** Standalone MockMvc requests need a company for {@link GatewayPolicyService}. */
    static final class FixedTenantFilter extends OncePerRequestFilter {
        private final String companyId;

        FixedTenantFilter(String companyId) {
            this.companyId = companyId;
        }

        @Override
        protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
                throws ServletException, IOException {
            TenantContext.set(companyId);
            try {
                chain.doFilter(request, response);
            } finally {
                TenantContext.clear();
            }
        }
    }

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
