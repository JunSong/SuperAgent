package com.superagent.storage.jdbc;

import com.superagent.core.task.TaskNoteStore;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;

/** Wires the JDBC {@link TaskNoteStore} onto MySQL. */
@Configuration(proxyBeanMethods = false)
public class TaskNoteStorageConfiguration {

    @Bean
    TaskNoteStore mysqlTaskNoteStore(@Qualifier("mysqlJdbcTemplate") JdbcTemplate jdbc) {
        return new JdbcTaskNoteStore(jdbc, JdbcTaskNoteStore.MYSQL_DDL);
    }
}
