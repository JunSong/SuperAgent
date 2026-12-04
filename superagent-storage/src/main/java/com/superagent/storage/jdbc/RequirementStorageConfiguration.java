package com.superagent.storage.jdbc;

import com.superagent.core.requirement.RequirementSourceConfigStore;
import com.superagent.core.requirement.RequirementStore;
import com.superagent.core.requirement.RequirementTrailStore;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;

/** Wires the requirement stores onto MySQL. */
@Configuration(proxyBeanMethods = false)
public class RequirementStorageConfiguration {

    @Bean
    RequirementStore mysqlRequirementStore(@Qualifier("mysqlJdbcTemplate") JdbcTemplate jdbc) {
        return new MysqlRequirementStore(jdbc);
    }

    @Bean
    RequirementTrailStore mysqlRequirementTrailStore(@Qualifier("mysqlJdbcTemplate") JdbcTemplate jdbc) {
        return new MysqlRequirementTrailStore(jdbc);
    }

    @Bean
    RequirementSourceConfigStore mysqlRequirementSourceConfigStore(@Qualifier("mysqlJdbcTemplate") JdbcTemplate jdbc) {
        return new MysqlRequirementSourceConfigStore(jdbc);
    }
}
