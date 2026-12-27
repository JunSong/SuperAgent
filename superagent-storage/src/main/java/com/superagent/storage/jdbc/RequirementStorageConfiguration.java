package com.superagent.storage.jdbc;

import com.superagent.core.requirement.RequirementStore;
import com.superagent.core.requirement.RequirementTrailStore;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;

/** Wires the requirement stores onto PostgreSQL. */
@Configuration(proxyBeanMethods = false)
public class RequirementStorageConfiguration {

    @Bean
    RequirementStore pgRequirementStore(@Qualifier("pgJdbcTemplate") JdbcTemplate jdbc) {
        return new PgRequirementStore(jdbc);
    }

    @Bean
    RequirementTrailStore pgRequirementTrailStore(@Qualifier("pgJdbcTemplate") JdbcTemplate jdbc) {
        return new PgRequirementTrailStore(jdbc);
    }

    @Bean
    com.superagent.core.requirement.RequirementScopeProposalStore pgRequirementScopeProposalStore(
            @Qualifier("pgJdbcTemplate") JdbcTemplate jdbc) {
        return new PgRequirementScopeProposalStore(jdbc);
    }
}
