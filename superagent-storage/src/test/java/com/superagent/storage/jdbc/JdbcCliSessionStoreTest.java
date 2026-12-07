package com.superagent.storage.jdbc;

import com.superagent.core.tenant.TenantContext;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** A CLI's session id: the latest one reported, per session and CLI; each company sees its own only. */
class JdbcCliSessionStoreTest {

    @Test
    void theLatestIdIsKeptPerSessionAndCliInItsCompany() {
        JdbcTemplate jdbc = new JdbcTemplate(new DriverManagerDataSource(
                "jdbc:h2:mem:cli-" + java.util.UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", ""));
        JdbcCliSessionStore store = new JdbcCliSessionStore(jdbc, JdbcCliSessionStore.MYSQL_DDL);

        TenantContext.run("acme", () -> {
            store.save("s1", "kimi", "k-1");
            store.save("s1", "kimi", "k-2");
            store.save("s1", "codex", "c-1");
            assertThat(store.find("s1", "kimi")).contains("k-2");
            assertThat(store.find("s1", "codex")).contains("c-1");
            assertThat(store.find("s2", "kimi")).isEmpty();
        });
        TenantContext.run("other", () -> assertThat(store.find("s1", "kimi")).as("another company's").isEmpty());
        assertThatThrownBy(() -> store.find("s1", "kimi")).as("no company, no query").isInstanceOf(RuntimeException.class);
    }
}
