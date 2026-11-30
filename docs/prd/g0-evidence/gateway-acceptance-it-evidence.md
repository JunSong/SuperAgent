# Gateway acceptance IT evidence (R14 / I-3)

Gated ITs are skipped by default `mvn test`. This file archives surefire summaries
from runs with env gates enabled. Source XMLs: `superagent-storage/target/surefire-reports/`.

## H2 default (always on CI / local) — refreshed 2026-11-30

| Suite | Tests | Failures | Errors | Skipped |
| --- | --- | --- | --- | --- |
| `GatewayMeteringTest` | 21 | 0 | 0 | 0 |
| `GatewayFloatMeteringTest` | 4 | 0 | 0 | 0 |
| `UsageStoreTest` | 4 | 0 | 0 | 0 |

Includes R14 I-3 H2 sink: `concurrentAbortVersusSettleConservesBalance`, and round-11
`readPathDedupsDuplicateIdsKeepingLatestTokens`.

```bash
mvn -pl superagent-storage -am test -Dsurefire.failIfNoSpecifiedTests=false \
  -Dtest=GatewayMeteringTest,GatewayFloatMeteringTest,UsageStoreTest
python3 scripts/test_gateway_long_soak_gates.py
```

## MySQL gated (`SUPERAGENT_MYSQL_ACCEPTANCE=1`) — refreshed 2026-11-30

| Class | Tests | Failures | Errors | Skipped |
| --- | --- | --- | --- | --- |
| `MysqlGatewayLedgerConcurrencyIT` | 2 | 0 | 0 | 0 |
| `MysqlGatewayLedgerAcceptanceIT` | 2 | 0 | 0 | 0 |
| `MysqlAnalyticsSchemaUpgradeAcceptanceIT` | 1 | 0 | 0 | 0 |

```bash
SUPERAGENT_MYSQL_ACCEPTANCE=1 mvn -pl superagent-storage -am test \
  -Dsurefire.failIfNoSpecifiedTests=false \
  -Dtest=MysqlGatewayLedgerConcurrencyIT,MysqlAnalyticsSchemaUpgradeAcceptanceIT,MysqlGatewayLedgerAcceptanceIT \
  -Dgateway.mysql.concurrency.threads=24 -Dgateway.mysql.concurrency.waves=8
```

## ClickHouse gated (`SUPERAGENT_CLICKHOUSE_ACCEPTANCE=1`)

| Class | Tests | Failures | Errors | Skipped | When |
| --- | --- | --- | --- | --- | --- |
| `ClickHouseUsageUpgradeAcceptanceIT` | 1 | 0 | 0 | 0 | 2026-11-30 re-run after M03; asserts store `between`/`forTask` dedup |
| `ClickHouseUsageDdlContractTest` | 1 | 0 | 0 | 0 | default suite (no env gate) |

Docker container used: `sa-clickhouse-drill`. Cursor sandbox cannot open `docker.sock` — host Terminal required.

## Gateway Mockito review passes

Must run **outside** Cursor sandbox (ByteBuddy self-attach):

```bash
mvn -pl superagent-gateway -am test -Dsurefire.failIfNoSpecifiedTests=false \
  -Dtest=ReviewEighthPassTest,ReviewNinthPassTest,ReviewTenthPassTest
```

2026-11-30 R14: Tests run 5, Failures 0 (includes I-1 `ReviewTenthPassTest`).
