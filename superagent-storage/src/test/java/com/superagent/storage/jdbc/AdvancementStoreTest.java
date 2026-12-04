package com.superagent.storage.jdbc;

import com.superagent.core.advancement.AdvanceAction;
import com.superagent.core.advancement.AdvancementRun;
import com.superagent.core.advancement.WaitKind;
import com.superagent.core.advancement.WorkItem;
import com.superagent.core.advancement.WorkItemType;
import com.superagent.core.tenant.TenantContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@ExtendWith(InCompany.class)
class AdvancementStoreTest {

    @Test
    void itemsLeaseOnceAndEverythingStaysInItsCompany() {
        MysqlAdvancementStore store = new MysqlAdvancementStore(new JdbcTemplate(new DriverManagerDataSource(
                "jdbc:h2:mem:advance-" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "")));
        Instant t = Instant.now().truncatedTo(ChronoUnit.MILLIS);
        WorkItem item = WorkItem.open(WorkItemType.TASK, "t1", "ada", null, WaitKind.QUESTION, "q1", t);
        store.save(item);

        assertThat(store.claim(WorkItemType.TASK, "t1", t, t.plus(Duration.ofMinutes(5)))).isTrue();
        assertThat(store.claim(WorkItemType.TASK, "t1", t.plusSeconds(1), t.plus(Duration.ofMinutes(5)))).isFalse(); // held
        assertThat(store.claim(WorkItemType.TASK, "t1", t.plus(Duration.ofMinutes(6)), t.plus(Duration.ofMinutes(9)))).isTrue(); // expired
        store.save(item.acted(AdvanceAction.RETRY_STRONGER, "checks ran out", t)); // saving keeps the lease
        assertThat(store.claim(WorkItemType.TASK, "t1", t.plus(Duration.ofMinutes(7)), t.plus(Duration.ofMinutes(9)))).isFalse();
        store.release(WorkItemType.TASK, "t1");
        assertThat(store.claim(WorkItemType.TASK, "t1", t.plus(Duration.ofMinutes(7)), t.plus(Duration.ofMinutes(9)))).isTrue();

        WorkItem back = store.find(WorkItemType.TASK, "t1").orElseThrow();
        assertThat(back.state()).isEqualTo(WorkItem.HANDLED);
        assertThat(back.autoSteps()).isEqualTo(1);
        assertThat(back.retried()).isTrue();

        store.log(new AdvancementRun("r1", WorkItemType.TASK, "t1", "ada", WaitKind.QUESTION, AdvanceAction.ANSWER, "in the brief", "yes", t));
        store.log(new AdvancementRun("r2", WorkItemType.TASK, "t1", "ada", WaitKind.QUESTION, AdvanceAction.ESCALATE, "unsure", null, t));
        assertThat(store.actedSince("ada", t.minusSeconds(1))).isEqualTo(1); // an escalation isn't acting
        assertThat(store.runs("ada", 10)).hasSize(2);

        TenantContext.run(InCompany.OTHER, () -> {
            assertThat(store.find(WorkItemType.TASK, "t1")).isEmpty();
            assertThat(store.claim(WorkItemType.TASK, "t1", t.plus(Duration.ofHours(1)), t.plus(Duration.ofHours(2)))).isFalse();
            assertThat(store.runs(null, 10)).isEmpty();
            assertThat(store.actedSince("ada", t.minusSeconds(1))).isZero();
        });
    }
}
