package com.superagent.storage.jdbc;

import com.superagent.core.task.TaskTurnRun;
import com.superagent.core.tenant.TenantContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.time.Instant;
import java.time.temporal.ChronoUnit;

import static org.assertj.core.api.Assertions.assertThat;

@ExtendWith(InCompany.class)
class TaskTurnRunStoreTest {

    /** One per task: a later turn's replaces it; found by its key too, in its own company only; gone when deleted. */
    @Test
    void aTasksRunningTurnIsKeptUntilDeletedInItsCompanyOnly() {
        JdbcTaskTurnRunStore store = new JdbcTaskTurnRunStore(new JdbcTemplate(new DriverManagerDataSource(
                "jdbc:h2:mem:turn-run-" + java.util.UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "")),
                JdbcTaskTurnRunStore.MYSQL_DDL);
        Instant at = Instant.now().truncatedTo(ChronoUnit.MILLIS);
        store.save(new TaskTurnRun("t1", "m1", "m1.1", "w1", null, "s1", "h-mcp", null, at));
        store.save(new TaskTurnRun("t1", "m2", "m2.1", "w1", "review", "s1", "h-mcp2", "h-gw", at));

        assertThat(store.find("t1")).hasValueSatisfying(r -> {
            assertThat(r.messageId()).isEqualTo("m2");
            assertThat(r.step()).isEqualTo("review");
            assertThat(r.gatewayTokenHash()).isEqualTo("h-gw");
            assertThat(r.startedAt()).isEqualTo(at);
        });
        assertThat(store.findByKey("m2.1")).isPresent();
        assertThat(store.findByKey("m1.1")).as("replaced").isEmpty();
        TenantContext.run(InCompany.OTHER, () -> assertThat(store.findByKey("m2.1")).isEmpty());

        store.delete("t1");
        assertThat(store.find("t1")).isEmpty();
    }
}
