package com.superagent.storage.jdbc;

import com.superagent.core.usage.UsageRecord;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Real-MySQL analytics schema upgrade drill (token_usage missing optional columns → ALTER on boot).
 * Mirrors the ClickHouse upgrade path in {@link JdbcUsageStore} when a live CH server is unavailable.
 * Enable with {@code SUPERAGENT_MYSQL_ACCEPTANCE=1}.
 */
@ExtendWith(InCompany.class)
class MysqlAnalyticsSchemaUpgradeAcceptanceIT {

    @Test
    void upgradesLegacyTokenUsageMissingRunIdAndContext() {
        Assumptions.assumeTrue("1".equals(System.getenv("SUPERAGENT_MYSQL_ACCEPTANCE")),
                "set SUPERAGENT_MYSQL_ACCEPTANCE=1 to run");

        String db = "sa_usage_upgrade_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        JdbcTemplate admin = adminJdbc();
        admin.execute("CREATE DATABASE `" + db + "`");
        try {
            JdbcTemplate jdbc = jdbcFor(db);
            jdbc.execute("""
                    CREATE TABLE token_usage (
                      company_id     VARCHAR(64)  NOT NULL,
                      id             VARCHAR(64)  NOT NULL,
                      at             DATETIME(3)  NOT NULL,
                      user_name      VARCHAR(128),
                      source         VARCHAR(32)  NOT NULL,
                      agent_id       VARCHAR(64),
                      task_id        VARCHAR(64),
                      session_id     VARCHAR(64),
                      cli            VARCHAR(32),
                      model          VARCHAR(128),
                      input_tokens   BIGINT NOT NULL,
                      cache_read     BIGINT NOT NULL,
                      cache_write    BIGINT NOT NULL,
                      cache_write_1h BIGINT NOT NULL,
                      output_tokens  BIGINT NOT NULL,
                      reasoning      BIGINT NOT NULL,
                      cost_usd       DOUBLE,
                      cli_cost_usd   DOUBLE,
                      PRIMARY KEY (company_id, id)
                    ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
                    """);
            jdbc.update("""
                    INSERT INTO token_usage (company_id, id, at, user_name, source, agent_id, task_id, session_id, cli,
                      model, input_tokens, cache_read, cache_write, cache_write_1h, output_tokens, reasoning, cost_usd, cli_cost_usd)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """,
                    InCompany.ID, "legacy-1", java.time.LocalDateTime.parse("2026-11-01T00:00:00"),
                    "ada", "chat", "dev", null, "s-upg", "deepseek", "m",
                    10, 0, 0, 0, 5, 0, null, null);

            Integer beforeRunId = jdbc.queryForObject("""
                    SELECT COUNT(*) FROM information_schema.columns
                    WHERE table_schema = ? AND table_name = 'token_usage' AND column_name = 'run_id'
                    """, Integer.class, db);
            assertThat(beforeRunId).isZero();

            JdbcUsageStore store = new JdbcUsageStore(jdbc, JdbcUsageStore.MYSQL_DDL);

            Integer afterRunId = jdbc.queryForObject("""
                    SELECT COUNT(*) FROM information_schema.columns
                    WHERE table_schema = ? AND table_name = 'token_usage' AND column_name = 'run_id'
                    """, Integer.class, db);
            Integer afterCtx = jdbc.queryForObject("""
                    SELECT COUNT(*) FROM information_schema.columns
                    WHERE table_schema = ? AND table_name = 'token_usage' AND column_name = 'context_tokens'
                    """, Integer.class, db);
            assertThat(afterRunId).isEqualTo(1);
            assertThat(afterCtx).isEqualTo(1);

            assertThat(store.latestChatTurn("s-upg")).satisfies(r -> {
                assertThat(r.id()).isEqualTo("legacy-1");
                assertThat(r.contextTokens()).isZero();
                assertThat(r.runId()).isNull();
            });

            Instant t = Instant.parse("2026-11-29T00:00:00Z");
            store.save(new UsageRecord("new-1", t, "ada", "chat", "dev", null, "s-upg", "deepseek", "m",
                    11, 0, 0, 0, 6, 0, 42, null, null, "run-upg-1"));
            assertThat(store.latestChatTurn("s-upg")).satisfies(r -> {
                assertThat(r.id()).isEqualTo("new-1");
                assertThat(r.contextTokens()).isEqualTo(42);
                assertThat(r.runId()).isEqualTo("run-upg-1");
            });

            // Second boot must be a no-op ALTER (idempotent upgrade).
            new JdbcUsageStore(jdbc, JdbcUsageStore.MYSQL_DDL);
            assertThat(store.latestChatTurn("s-upg").runId()).isEqualTo("run-upg-1");
        } finally {
            admin.execute("DROP DATABASE IF EXISTS `" + db + "`");
        }
    }

    private static JdbcTemplate adminJdbc() {
        String host = System.getenv().getOrDefault("SUPERAGENT_MYSQL_URL",
                "jdbc:mysql://127.0.0.1:3306/superagent?connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true");
        // Strip database path for CREATE DATABASE.
        String base = host.replaceFirst("/superagent(\\?|$)", "/$1");
        if (base.equals(host)) {
            base = "jdbc:mysql://127.0.0.1:3306/?connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true";
        }
        return jdbc(base);
    }

    private static JdbcTemplate jdbcFor(String db) {
        return jdbc("jdbc:mysql://127.0.0.1:3306/" + db
                + "?connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true");
    }

    private static JdbcTemplate jdbc(String url) {
        String user = System.getenv().getOrDefault("SUPERAGENT_MYSQL_USER", "root");
        String pass = System.getenv().getOrDefault("SUPERAGENT_MYSQL_PASSWORD", "");
        DriverManagerDataSource ds = new DriverManagerDataSource(url, user, pass);
        ds.setDriverClassName("com.mysql.cj.jdbc.Driver");
        return new JdbcTemplate(ds);
    }
}
