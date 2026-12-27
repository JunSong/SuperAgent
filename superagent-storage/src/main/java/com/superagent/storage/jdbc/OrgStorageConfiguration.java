package com.superagent.storage.jdbc;

import com.superagent.core.org.OrgStore;
import com.superagent.core.org.OrgSyncEventStore;
import com.superagent.core.org.OrgSyncRunStore;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;

/** Wires the JDBC {@link OrgStore} onto PostgreSQL. */
@Configuration(proxyBeanMethods = false)
public class OrgStorageConfiguration {

    @Bean
    OrgStore pgOrgStore(@Qualifier("pgJdbcTemplate") JdbcTemplate jdbc) {
        return new PgOrgStore(jdbc);
    }

    @Bean
    OrgSyncRunStore pgOrgSyncRunStore(@Qualifier("pgJdbcTemplate") JdbcTemplate jdbc) {
        return new PgOrgSyncRunStore(jdbc);
    }

    @Bean
    OrgSyncEventStore pgOrgSyncEventStore(@Qualifier("pgJdbcTemplate") JdbcTemplate jdbc) {
        return new PgOrgSyncEventStore(jdbc);
    }
}
