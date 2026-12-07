package com.superagent.storage.jdbc;

import com.superagent.core.file.FileUploadStore;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;

/** Wires the JDBC {@link FileUploadStore} onto MySQL. */
@Configuration(proxyBeanMethods = false)
public class FileUploadStorageConfiguration {

    @Bean
    FileUploadStore mysqlFileUploadStore(@Qualifier("mysqlJdbcTemplate") JdbcTemplate jdbc) {
        return new JdbcFileUploadStore(jdbc, JdbcFileUploadStore.MYSQL_DDL);
    }
}
