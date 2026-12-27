package com.superagent.storage.jdbc;

import com.superagent.core.org.OrgSyncEvent;
import com.superagent.core.org.OrgSyncRun;
import com.superagent.core.tenant.TenantContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Instant;
import java.time.temporal.ChronoUnit;

import static org.assertj.core.api.Assertions.assertThat;

/** Directory sync bookkeeping on PostgreSQL: events are taken once, runs list newest first, companies stay apart. */
@ExtendWith(InCompany.class)
class OrgSyncStoresTest {

    private final JdbcTemplate db = PgTestDb.fresh("orgsync");
    private final Instant now = Instant.now().truncatedTo(ChronoUnit.MILLIS);

    @Test
    void anEventIsTakenOnceAndRunsListNewestFirst() {
        PgOrgSyncEventStore events = new PgOrgSyncEventStore(db);
        assertThat(events.add(new OrgSyncEvent("feishu", "ev-1", "user.updated", now))).isTrue();
        assertThat(events.add(new OrgSyncEvent("feishu", "ev-1", "user.updated", now))).isFalse();
        TenantContext.run(InCompany.OTHER, () ->
                assertThat(events.add(new OrgSyncEvent("feishu", "ev-1", "user.updated", now))).isTrue());
        events.pruneBefore(now.plusSeconds(1));
        assertThat(events.add(new OrgSyncEvent("feishu", "ev-1", "user.updated", now))).isTrue(); // pruned: new again

        PgOrgSyncRunStore runs = new PgOrgSyncRunStore(db);
        runs.save(new OrgSyncRun("r1", "feishu", now.minusSeconds(60), now.minusSeconds(50), "ok", 3, 1, 0, 0, null));
        runs.save(new OrgSyncRun("r2", "feishu", now, now.plusSeconds(5), "failed", 0, 0, 0, 0, "timeout"));
        assertThat(runs.recent(10)).extracting(OrgSyncRun::id).containsExactly("r2", "r1");
        assertThat(runs.recent(10).get(0).startedAt()).isEqualTo(now);
        TenantContext.run(InCompany.OTHER, () -> assertThat(runs.recent(10)).isEmpty());
    }
}
