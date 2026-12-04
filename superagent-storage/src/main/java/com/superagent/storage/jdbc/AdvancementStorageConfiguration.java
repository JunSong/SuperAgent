package com.superagent.storage.jdbc;

import com.superagent.core.advancement.AdvancementStore;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;

/** Wires the JDBC {@link AdvancementStore} onto MySQL. */
@Configuration(proxyBeanMethods = false)
public class AdvancementStorageConfiguration {

    @Bean
    AdvancementStore mysqlAdvancementStore(@Qualifier("mysqlJdbcTemplate") JdbcTemplate jdbc) {
        return new MysqlAdvancementStore(jdbc);
    }
}
