package com.superagent.web.settings;

import com.superagent.api.ApiPaths;
import com.superagent.core.settings.SystemSettingStore;
import com.superagent.core.tenant.TenantContext;
import com.superagent.gateway.GatewayPolicyService;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.intercept.AuthorizationFilter;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.junit.jupiter.SpringExtension;
import org.springframework.test.context.web.WebAppConfiguration;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

import java.io.IOException;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Production {@code SecurityConfig} rule: {@code /api/v1/settings/**} requires {@code ROLE_ADMIN}.
 * Uses the same matcher via a Spring Security filter chain + MockMvc (no listen port).
 */
@ExtendWith(SpringExtension.class)
@ContextConfiguration(classes = GatewaySettingsSecurityTest.Cfg.class)
@WebAppConfiguration
class GatewaySettingsSecurityTest {

    @Autowired
    WebApplicationContext context;
    @Autowired
    AtomicReference<TenantStore> storeRef;
    @Autowired
    AtomicReference<GatewayPolicyService> policyRef;

    MockMvc mvc;

    @BeforeEach
    void setUp() {
        mvc = MockMvcBuilders.webAppContextSetup(context)
                .apply(springSecurity())
                .build();
    }

    @Test
    void memberPutReturns403AndLeavesInheritedPolicy() throws Exception {
        TenantStore store = storeRef.get();
        GatewayPolicyService policy = policyRef.get();
        TenantContext.run("co-a", () -> {
            assertThat(policy.managedClisInherited()).isTrue();
            assertThat(store.all()).doesNotContainKey("gateway.managed-clis");
        });

        mvc.perform(put(ApiPaths.SETTINGS_GATEWAY)
                        .with(user("bob").roles("USER"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"managedClis\":[]}"))
                .andExpect(status().isForbidden());

        TenantContext.run("co-a", () -> {
            assertThat(policy.managedClisInherited()).isTrue();
            assertThat(store.all()).doesNotContainKey("gateway.managed-clis");
            assertThat(policy.get().managedClis()).containsExactly("deepseek");
        });

        mvc.perform(put(ApiPaths.SETTINGS_GATEWAY)
                        .with(user("alice").roles("ADMIN"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"managedClis\":[]}"))
                .andExpect(status().isOk());

        TenantContext.run("co-a", () -> {
            assertThat(policy.managedClisInherited()).isFalse();
            assertThat(policy.get().managedClis()).isEmpty();
        });
    }

    @Configuration
    @EnableWebMvc
    @EnableWebSecurity
    static class Cfg {
        private final TenantStore store = new TenantStore();
        private final GatewayPolicyService policy = new GatewayPolicyService(store, "deepseek");

        @Bean
        AtomicReference<TenantStore> storeRef() {
            return new AtomicReference<>(store);
        }

        @Bean
        AtomicReference<GatewayPolicyService> policyRef() {
            return new AtomicReference<>(policy);
        }

        @Bean
        GatewaySettingsController gatewaySettingsController() {
            return new GatewaySettingsController(policy);
        }

        @Bean
        SecurityFilterChain filterChain(HttpSecurity http) throws Exception {
            http.csrf(AbstractHttpConfigurer::disable)
                    .addFilterAfter(new FixedTenantFilter("co-a"), AuthorizationFilter.class)
                    .authorizeHttpRequests(auth -> auth
                            .requestMatchers(HttpMethod.GET, "/api/v1/settings").authenticated()
                            .requestMatchers("/api/v1/settings/**").hasRole("ADMIN")
                            .anyRequest().authenticated())
                    .httpBasic(Customizer.withDefaults());
            return http.build();
        }
    }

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
