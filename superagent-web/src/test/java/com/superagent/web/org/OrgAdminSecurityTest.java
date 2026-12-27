package com.superagent.web.org;

import com.superagent.event.orgsync.OrgSyncService;
import com.superagent.platform.org.OrgService;
import com.superagent.platform.org.OrgSuiteService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.junit.jupiter.SpringExtension;
import org.springframework.test.context.web.WebAppConfiguration;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** The organisation endpoints are administrators only, enforced on the controller itself, not just by the URL rule. */
@ExtendWith(SpringExtension.class)
@ContextConfiguration(classes = OrgAdminSecurityTest.Cfg.class)
@WebAppConfiguration
class OrgAdminSecurityTest {

    @Autowired
    WebApplicationContext context;
    @Autowired
    OrgService org;

    MockMvc mvc;

    @BeforeEach
    void setUp() {
        mvc = MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build();
    }

    @Test
    void aMemberCannotMutateTheOrganisation() throws Exception {
        mvc.perform(post("/api/v1/org/departments").with(user("bob").roles("USER"))
                        .contentType("application/json").content("{\"name\":\"Platform\"}"))
                .andExpect(status().isForbidden());
    }

    @Test
    void anAdministratorPassesTheGuard() throws Exception {
        when(org.createDepartment(any()))
                .thenReturn(new com.superagent.api.org.OrgDepartmentDto("d-1", "Platform", null, 0,
                        null, null, null, null, 0, java.util.List.<com.superagent.api.org.OrgDepartmentDto>of()));
        mvc.perform(post("/api/v1/org/departments").with(user("ada").roles("ADMIN"))
                        .contentType("application/json").content("{\"name\":\"Platform\"}"))
                .andExpect(status().isOk());
    }

    @Configuration
    @EnableWebMvc
    @EnableWebSecurity
    @EnableMethodSecurity
    static class Cfg {

        @Bean
        OrgService org() {
            return mock(OrgService.class);
        }

        @Bean
        OrgAdminController controller(OrgService org) {
            return new OrgAdminController(org, mock(OrgSuiteService.class), mock(OrgSyncService.class));
        }

        @Bean
        SecurityFilterChain chain(HttpSecurity http) throws Exception {
            http.csrf(AbstractHttpConfigurer::disable)
                    .authorizeHttpRequests(auth -> auth.anyRequest().permitAll());
            return http.build();
        }
    }
}
