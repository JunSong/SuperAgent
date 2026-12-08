package com.superagent.storage.jdbc;

import com.superagent.core.tenant.TenantContext;
import com.superagent.core.worker.WorkerPreferenceStore;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** One preferred Worker per employee and place, replaced when it changes; each company sees its own only. */
class JdbcWorkerPreferenceStoreTest {

    @Test
    void anEmployeesPreferredWorkerIsReplacedAndKeptPerCompany() {
        JdbcTemplate jdbc = new JdbcTemplate(new DriverManagerDataSource(
                "jdbc:h2:mem:pref-" + java.util.UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", ""));
        JdbcWorkerPreferenceStore store = new JdbcWorkerPreferenceStore(jdbc);
        String cloud = WorkerPreferenceStore.CLOUD;

        TenantContext.run("acme", () -> {
            assertThat(store.find("u1", cloud)).isEmpty();
            store.save("u1", cloud, "w1", Instant.now());
            store.save("u1", cloud, "w2", Instant.now());
            assertThat(store.find("u1", cloud)).contains("w2");
        });
        TenantContext.run("other", () -> assertThat(store.find("u1", cloud)).as("another company's").isEmpty());
        assertThatThrownBy(() -> store.find("u1", cloud)).as("no company, no query").isInstanceOf(RuntimeException.class);
        new JdbcWorkerPreferenceStore(jdbc); // started again: kept
        TenantContext.run("acme", () -> assertThat(store.find("u1", cloud)).contains("w2"));
    }
}
