package com.superagent.storage.jdbc;

import com.superagent.core.usage.UsageRecord;
import com.superagent.core.tenant.TenantContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

@ExtendWith(InCompany.class)
class UsageStoreTest {

    @Test
    void keepsUsageByTaskAndByPersonOverTime() {
        JdbcUsageStore store = new JdbcUsageStore(new JdbcTemplate(new DriverManagerDataSource(
                "jdbc:h2:mem:usage-" + java.util.UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "")), JdbcUsageStore.MYSQL_DDL);
        Instant t = Instant.parse("2026-11-07T00:00:00Z");
        store.save(new UsageRecord("a", t, "ada", "task", "dev", "t1", "s1", "claude", "opus", 100, 2000, 300, 0, 50, 10, 2400, 0.12, 0.13));
        store.save(new UsageRecord("b", t.plusSeconds(60), "ada", "chat", "dev", null, "s2", "codex", "gpt", 10, 0, 0, 0, 5, 0, 10, null, null));
        store.save(new UsageRecord("c", t.plusSeconds(120), "bob", "task", null, "t2", null, "claude", "haiku", 1, 0, 0, 0, 1, 0, 1, 0.0, null));

        assertThat(store.forTask("t1")).singleElement().satisfies(r -> {
            assertThat(r.total()).isEqualTo(2450);
            assertThat(r.costUsd()).isEqualTo(0.12);
        });
        assertThat(store.between("ada", t, t.plusSeconds(3600))).extracting(UsageRecord::id).containsExactly("a", "b");
        assertThat(store.between(null, t.plusSeconds(1), t.plusSeconds(3600))).extracting(UsageRecord::id).containsExactly("b", "c");
        assertThat(store.between("ada", t, t.plusSeconds(3600)).get(1).costUsd()).isNull();

        assertThat(store.latestChatTurn("s2").id()).isEqualTo("b");
        assertThat(store.latestChatTurn("s2").contextTokens()).isEqualTo(10);
        assertThat(store.latestChatTurn("s1")).isNull(); // a task's record isn't a chat turn

        TenantContext.run(InCompany.OTHER, () -> {
            assertThat(store.latestChatTurn("s2")).isNull();
            assertThat(store.forTask("t1")).isEmpty();
            assertThat(store.between(null, t, t.plusSeconds(3600))).isEmpty();
        });
    }

    @Test
    void readPathDedupsDuplicateIdsKeepingLatestTokens() {
        // No PRIMARY KEY so H2 can mimic ClickHouse MergeTree append duplicates.
        String ddl = """
                CREATE TABLE IF NOT EXISTS token_usage (
                  company_id     VARCHAR(64)  NOT NULL,
                  id             VARCHAR(64)  NOT NULL,
                  at             DATETIME(3)  NOT NULL,
                  user_name      VARCHAR(128),
                  source         VARCHAR(32)  NOT NULL,
                  agent_id       VARCHAR(64),
                  task_id        VARCHAR(64),
                  session_id     VARCHAR(64),
                  run_id         VARCHAR(64),
                  cli            VARCHAR(32),
                  model          VARCHAR(128),
                  input_tokens   BIGINT NOT NULL,
                  cache_read     BIGINT NOT NULL,
                  cache_write    BIGINT NOT NULL,
                  cache_write_1h BIGINT NOT NULL,
                  output_tokens  BIGINT NOT NULL,
                  reasoning      BIGINT NOT NULL,
                  context_tokens BIGINT,
                  cost_usd       DOUBLE,
                  cli_cost_usd   DOUBLE
                )
                """;
        JdbcTemplate jdbc = new JdbcTemplate(new DriverManagerDataSource(
                "jdbc:h2:mem:usage-dedup-" + java.util.UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", ""));
        JdbcUsageStore store = new JdbcUsageStore(jdbc, ddl);
        Instant t = Instant.parse("2026-11-29T08:00:00Z");
        UsageRecord first = new UsageRecord("same", t, "ada", "task", "dev", "t-dedup", "s1",
                "deepseek", "m", 10, 0, 0, 0, 1, 0, 10, null, null, "run-a");
        UsageRecord later = new UsageRecord("same", t.plusSeconds(5), "ada", "task", "dev", "t-dedup", "s1",
                "deepseek", "m", 10, 0, 0, 0, 5, 0, 15, null, null, "run-a");
        store.save(first);
        store.save(first);
        store.save(later);
        UsageRecord other = new UsageRecord("other", t.plusSeconds(1), "ada", "task", "dev", "t-dedup", "s2",
                "deepseek", "m", 2, 0, 0, 0, 1, 0, 3, null, null, "run-b");
        store.save(other);

        assertThat(store.forTask("t-dedup")).extracting(UsageRecord::id).containsExactlyInAnyOrder("same", "other");
        assertThat(store.forTask("t-dedup").stream().mapToLong(UsageRecord::total).sum()).isEqualTo(15 + 3);
        assertThat(store.between("ada", t.minusSeconds(1), t.plusSeconds(3600)))
                .extracting(UsageRecord::id).containsExactlyInAnyOrder("same", "other");
        assertThat(store.between("ada", t.minusSeconds(1), t.plusSeconds(3600)).stream()
                .filter(r -> "same".equals(r.id())).findFirst()).hasValueSatisfying(r -> {
            assertThat(r.output()).isEqualTo(5);
            assertThat(r.total()).isEqualTo(15);
        });
        TenantContext.run(InCompany.OTHER, () -> assertThat(store.forTask("t-dedup")).isEmpty());
    }

    @Test
    void runIdRoundTripsOnSaveAndLoad() {
        JdbcUsageStore store = new JdbcUsageStore(new JdbcTemplate(new DriverManagerDataSource(
                "jdbc:h2:mem:usage-runid-" + java.util.UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "")),
                JdbcUsageStore.MYSQL_DDL);
        Instant t = Instant.parse("2026-11-26T12:00:00Z");
        store.save(new UsageRecord("r1", t, "ada", "chat", "dev", null, "session-keep", "deepseek", "m",
                7, 0, 0, 0, 0, 0, 7, null, null, "managed-run-9"));
        assertThat(store.latestChatTurn("session-keep")).satisfies(r -> {
            assertThat(r.sessionId()).isEqualTo("session-keep");
            assertThat(r.runId()).isEqualTo("managed-run-9");
            assertThat(r.total()).isEqualTo(7);
        });
        assertThat(store.between("ada", t, t.plusSeconds(1))).singleElement()
                .extracting(UsageRecord::runId).isEqualTo("managed-run-9");
    }

    @Test
    void addsTheContextColumnToATableMadeBeforeIt() {
        String url = "jdbc:h2:mem:usage-old-" + java.util.UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1";
        JdbcTemplate jdbc = new JdbcTemplate(new DriverManagerDataSource(url, "sa", ""));
        // The table as it was before context_tokens existed: CREATE TABLE IF NOT EXISTS won't change it.
        String before = JdbcUsageStore.MYSQL_DDL.lines()
                .filter(l -> !l.contains("context_tokens"))
                .reduce((a, b) -> a + "\n" + b).orElseThrow();
        jdbc.execute(before);
        jdbc.update("INSERT INTO token_usage (company_id, id, at, user_name, source, agent_id, task_id, session_id, cli, "
                        + "model, input_tokens, cache_read, cache_write, cache_write_1h, output_tokens, reasoning, cost_usd, "
                        + "cli_cost_usd) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                InCompany.ID, "old", java.time.LocalDateTime.parse("2026-11-20T00:00:00"), "ada", "chat", "dev", null,
                "s8", "claude", "opus", 10, 30_000, 0, 0, 5, 0, null, null);

        JdbcUsageStore store = new JdbcUsageStore(jdbc, JdbcUsageStore.MYSQL_DDL);
        // The row made before the column existed has no single-request figure: 0, so only turns decide for it.
        assertThat(store.latestChatTurn("s8").contextTokens()).isZero();
        store.save(new UsageRecord("a", Instant.parse("2026-11-21T00:00:00Z"), "ada", "chat", "dev", null, "s8", "claude",
                "opus", 10, 30_000, 0, 0, 5, 0, 30_010, null, null));
        assertThat(store.latestChatTurn("s8").contextTokens()).isEqualTo(30_010);
    }
}
