package com.superagent.storage.jdbc;

import com.superagent.core.tenant.TenantContext;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** A task's notes: one per name, replaced when handed in again; each company sees its own only. */
class JdbcTaskNoteStoreTest {

    @Test
    void aNoteOfTheSameNameReplacesTheLastAndStaysInItsCompany() {
        JdbcTemplate jdbc = new JdbcTemplate(new DriverManagerDataSource(
                "jdbc:h2:mem:note-" + java.util.UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", ""));
        JdbcTaskNoteStore store = new JdbcTaskNoteStore(jdbc, JdbcTaskNoteStore.MYSQL_DDL);

        TenantContext.run("acme", () -> {
            store.put("t1", "资料", "第一版");
            store.put("t1", "证据", "### E1 | 代码 | x");
            store.put("t1", "资料", "第二版");
            assertThat(store.notes("t1")).containsOnly(java.util.Map.entry("资料", "第二版"), java.util.Map.entry("证据", "### E1 | 代码 | x"));
        });
        TenantContext.run("other", () -> assertThat(store.notes("t1")).as("another company's").isEmpty());
        assertThatThrownBy(() -> store.notes("t1")).as("no company, no query").isInstanceOf(RuntimeException.class);
    }
}
