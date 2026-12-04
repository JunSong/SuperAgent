package com.superagent.storage.jdbc;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** Always-on contract for the ClickHouse analytics DDL used by the upgrade drill. */
class ClickHouseUsageDdlContractTest {

    @Test
    void clickHouseDdlIsMergeTreeWithProjectionColumns() {
        String ddl = JdbcUsageStore.CLICKHOUSE_DDL;
        assertThat(ddl).contains("ENGINE = MergeTree");
        assertThat(ddl).contains("ORDER BY (company_id, at, id)");
        assertThat(ddl).contains("context_tokens");
        assertThat(ddl).contains("run_id");
        assertThat(ddl).contains("cli_cost_usd");
        // Upgrade path adds Nullable types for missing columns on older tables.
        assertThat(ddl).contains("Nullable(Int64)").contains("Nullable(String)");
    }
}
