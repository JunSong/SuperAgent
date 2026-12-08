package com.superagent.storage.jdbc;

import com.superagent.core.worker.WorkerStore;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;

/** Wires the JDBC {@link WorkerStore} and employees' preferred Workers onto MySQL. */
@Configuration(proxyBeanMethods = false)
public class WorkerStorageConfiguration {

    @Bean
    WorkerStore mysqlWorkerStore(@Qualifier("mysqlJdbcTemplate") JdbcTemplate jdbc) {
        return new JdbcWorkerStore(jdbc);
    }

    @Bean
    com.superagent.core.worker.WorkerBindingStore mysqlWorkerBindingStore(@Qualifier("mysqlJdbcTemplate") JdbcTemplate jdbc) {
        return new JdbcWorkerBindingStore(jdbc);
    }

    @Bean
    com.superagent.core.worker.WorkerPreferenceStore mysqlWorkerPreferenceStore(@Qualifier("mysqlJdbcTemplate") JdbcTemplate jdbc) {
        return new JdbcWorkerPreferenceStore(jdbc);
    }

    @Bean
    com.superagent.core.worker.RunLocationStore mysqlRunLocationStore(@Qualifier("mysqlJdbcTemplate") JdbcTemplate jdbc) {
        return new JdbcRunLocationStore(jdbc);
    }
}
