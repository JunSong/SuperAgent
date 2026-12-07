package com.superagent.storage.jdbc;

import com.superagent.core.chat.CliSessionStore;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;

/** Wires the JDBC {@link CliSessionStore} onto MySQL. */
@Configuration(proxyBeanMethods = false)
public class CliSessionStorageConfiguration {

    @Bean
    CliSessionStore mysqlCliSessionStore(@Qualifier("mysqlJdbcTemplate") JdbcTemplate jdbc) {
        return new JdbcCliSessionStore(jdbc, JdbcCliSessionStore.MYSQL_DDL);
    }
}
