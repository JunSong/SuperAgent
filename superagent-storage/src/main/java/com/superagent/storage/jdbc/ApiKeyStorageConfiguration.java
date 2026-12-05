package com.superagent.storage.jdbc;

import com.superagent.core.apikey.ApiKeyStore;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;

/** Wires the JDBC {@link ApiKeyStore} onto MySQL. */
@Configuration(proxyBeanMethods = false)
public class ApiKeyStorageConfiguration {

    @Bean
    ApiKeyStore mysqlApiKeyStore(@Qualifier("mysqlJdbcTemplate") JdbcTemplate jdbc) {
        return new MysqlApiKeyStore(jdbc);
    }
}
