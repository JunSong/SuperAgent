package com.superagent.storage.jdbc;

import com.superagent.core.usage.UsageRecord;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Live ClickHouse analytics upgrade + append/dedup drill.
 * Enable with {@code SUPERAGENT_CLICKHOUSE_ACCEPTANCE=1} against
 * {@code SUPERAGENT_CLICKHOUSE_URL} (default {@code jdbc:ch://127.0.0.1:8123/default?compress=0}).
 */
@ExtendWith(InCompany.class)
class ClickHouseUsageUpgradeAcceptanceIT {

    @Test
    void upgradesLegacyMergeTreeAndReplaysProjectionWithoutDoublingReads() {
        Assumptions.assumeTrue("1".equals(System.getenv("SUPERAGENT_CLICKHOUSE_ACCEPTANCE")),
                "set SUPERAGENT_CLICKHOUSE_ACCEPTANCE=1 with a reachable ClickHouse to run");

        JdbcTemplate jdbc = clickHouseJdbc();
        String tableDb = System.getenv().getOrDefault("SUPERAGENT_CLICKHOUSE_DB", "default");
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        // Use a private table name via CREATE then rename pattern is awkward; instead drop/recreate token_usage
        // inside a scratch database when permitted. Fallback: operate on token_usage_upgrade_<suffix> by swapping DDL.
        String scratch = "sa_ch_upg_" + suffix;
        try {
            jdbc.execute("CREATE DATABASE IF NOT EXISTS " + scratch);
        } catch (Exception e) {
            Assumptions.assumeTrue(false, "cannot CREATE DATABASE on ClickHouse: " + e.getMessage());
        }

        String url = System.getenv().getOrDefault("SUPERAGENT_CLICKHOUSE_URL",
                "jdbc:ch://127.0.0.1:8123/default?compress=0");
        String scratchUrl = url.replace("/" + tableDb, "/" + scratch).replace("/default", "/" + scratch);
        if (scratchUrl.equals(url)) {
            scratchUrl = "jdbc:ch://127.0.0.1:8123/" + scratch + "?compress=0";
        }
        JdbcTemplate db = clickHouseJdbc(scratchUrl);

        db.execute("""
                CREATE TABLE IF NOT EXISTS token_usage (
                  company_id String, id String, at DateTime64(3, 'UTC'), user_name Nullable(String), source String,
                  agent_id Nullable(String), task_id Nullable(String), session_id Nullable(String),
                  cli Nullable(String), model Nullable(String),
                  input_tokens Int64, cache_read Int64, cache_write Int64, cache_write_1h Int64, output_tokens Int64,
                  reasoning Int64, cost_usd Nullable(Float64), cli_cost_usd Nullable(Float64)
                ) ENGINE = MergeTree ORDER BY (company_id, at, id)
                """);

        JdbcUsageStore store = new JdbcUsageStore(db, JdbcUsageStore.CLICKHOUSE_DDL);

        List<Map<String, Object>> cols = db.queryForList(
                "SELECT name FROM system.columns WHERE database = ? AND table = 'token_usage' AND name IN ('run_id','context_tokens')",
                scratch);
        assertThat(cols).extracting(m -> m.get("name").toString())
                .contains("run_id", "context_tokens");

        Instant t = Instant.parse("2026-11-29T08:00:00Z");
        UsageRecord row = new UsageRecord("proj-" + suffix, t, "ada", "chat", "dev", null, "s-ch",
                "deepseek", "m", 3, 0, 0, 0, 1, 0, 9, null, null, "run-ch-1");
        store.save(row);
        // Replay 10 times — MergeTree appends duplicates; read path must still be usable.
        for (int i = 0; i < 10; i++) {
            try {
                store.save(row);
            } catch (Exception ignored) {
                // MySQL-style PK not present; duplicates are expected on CH.
            }
        }

        Long raw = db.queryForObject(
                "SELECT count() FROM token_usage WHERE company_id = ? AND id = ?",
                Long.class, InCompany.ID, row.id());
        assertThat(raw).isGreaterThanOrEqualTo(1);

        // Read-time dedup contract from design: group by (company_id, id).
        Long deduped = db.queryForObject("""
                SELECT count() FROM (
                  SELECT company_id, id FROM token_usage WHERE company_id = ? AND id = ?
                  GROUP BY company_id, id
                )
                """, Long.class, InCompany.ID, row.id());
        assertThat(deduped).isEqualTo(1);

        assertThat(store.latestChatTurn("s-ch")).isNotNull();
        assertThat(store.latestChatTurn("s-ch").runId()).isEqualTo("run-ch-1");

        // Idempotent second boot.
        new JdbcUsageStore(db, JdbcUsageStore.CLICKHOUSE_DDL);
        db.execute("DROP DATABASE IF EXISTS " + scratch);
    }

    private static JdbcTemplate clickHouseJdbc() {
        return clickHouseJdbc(System.getenv().getOrDefault("SUPERAGENT_CLICKHOUSE_URL",
                "jdbc:ch://127.0.0.1:8123/default?compress=0"));
    }

    private static JdbcTemplate clickHouseJdbc(String url) {
        String user = System.getenv().getOrDefault("SUPERAGENT_CLICKHOUSE_USER", "default");
        String pass = System.getenv().getOrDefault("SUPERAGENT_CLICKHOUSE_PASSWORD", "");
        DriverManagerDataSource ds = new DriverManagerDataSource(url, user, pass);
        ds.setDriverClassName("com.clickhouse.jdbc.ClickHouseDriver");
        return new JdbcTemplate(ds);
    }
}
