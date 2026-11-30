# Model gateway · local integration acceptance

| Field | Value |
| --- | --- |
| Date | 2026-11-30 |
| Branch | `feat/model-gateway` |
| HEAD | local round-11 M01/M02/M03 remediation atop `c804874` (update after commit) |
| Server | `scripts/run-local.sh` on `:18080` against MySQL `127.0.0.1:3306/superagent` |
| Org | `demo` / `demo` (password `SuperAgent2026!`) |
| Scope | Round-10/14 residuals + round-11 acceptance gates (SSE done payload, ledger conservation, CH read dedup) |
| Report | [`g0-evidence/gateway-long-soak-report.json`](g0-evidence/gateway-long-soak-report.json) · live companion [`gateway-long-soak-report.live-ok-2026-11-30.json`](g0-evidence/gateway-long-soak-report.live-ok-2026-11-30.json) |
| Notes | [`g0-evidence/gateway-long-soak-notes.md`](g0-evidence/gateway-long-soak-notes.md) · [`g0-evidence/gateway-acceptance-it-evidence.md`](g0-evidence/gateway-acceptance-it-evidence.md) |

## Pass line

- Soft managed DeepSeek: settle succeeds; balances conserve via ledger attribution.
- Hard `hardQuotaClis=deepseek`: count failure → 0 outbound; success path settles.
- Same-turn float after exact B; new turn refused without prior attempt.
- beginSend-after deadline / known-unsent → CANCELLED + refund (not PENDING).
- `sendAsync` sync reject after beginSend → `abortUnsent` (not PENDING).
- True outbound failure → PENDING; reconcile can finish.
- No cross-tenant abort/refund.
- Concurrent abort/settle under load conserves ledger (H2 default + MySQL gated); tight-budget reserve ≤1 outbound.
- Analytics schema upgrade adds missing columns idempotently.
- ClickHouse MergeTree replays: store `between` / `forTask` count each business id once.
- Long soak: script-written report; live success requires `done` payload == token; all requested turns must pass.

## Checklist

| # | Case | How | Result | Notes |
| --- | --- | --- | --- | --- |
| A0 | Regression suite | `ReviewEighth/Ninth/Tenth` + metering + UpstreamProxy* + UsageStore dedup | ✅ | gateway Mockito outside sandbox |
| A1 | Meta up | `curl /api/v1/meta` | ✅ | |
| A2–A6 | Soft/hard DeepSeek paths | prior pass | ✅ | see earlier notes |
| A7–A12 | Float / abort / reconcile / UI / tenant | MySQL IT + IronBee | ✅ | unique company ids |
| A13 | MySQL concurrent abort/settle | `MysqlGatewayLedgerConcurrencyIT` | ✅ | gated; H2 sink in `GatewayMeteringTest` |
| A14 | Concurrent tight budget | same IT | ✅ | 1 ok + 19 `QUOTA_INSUFFICIENT` |
| A15 | Analytics schema upgrade | `MysqlAnalyticsSchemaUpgradeAcceptanceIT` | ✅ | legacy table → ALTER; 2nd boot no-op |
| A16 | ClickHouse DDL contract | `ClickHouseUsageDdlContractTest` | ✅ | MergeTree + columns |
| A17 | ClickHouse live upgrade + store dedup | `ClickHouseUsageUpgradeAcceptanceIT` | ✅ | 2026-11-30 re-run; asserts `between`/`forTask` not ad-hoc GROUP BY |
| A18 | Long soak gates | `scripts/gateway-long-soak.py` + `test_gateway_long_soak_gates.py` | ✅ | M01 done-payload exact match; M02 ledger conservation; offline 12 negatives |

## Environment notes

- **Sandbox**: Cursor sandbox breaks Mockito MockMaker and cannot kill `:18080`; run soak/gateway tests unsandboxed.
- **QUOTA_EXHAUSTED**: raise `base_quota` (or reclaim settled) before live soak when `settled+reserved ≥ baseQuota`.
- **Model pass-over**: failed deepseek-flash may hop to grok for ~10 minutes; clear by waiting or restarting the server.
- **ClickHouse**: Docker `sa-clickhouse-drill` on `:8123`; Cursor sandbox cannot open `docker.sock`.
- **Evidence provenance**: only script-written JSON is authoritative; notes hold manual appendices.

## How to re-run

```bash
python3 scripts/test_gateway_long_soak_gates.py

mvn -pl superagent-storage -am test -Dsurefire.failIfNoSpecifiedTests=false \
  -Dtest=UsageStoreTest,GatewayMeteringTest,GatewayFloatMeteringTest

SUPERAGENT_MYSQL_ACCEPTANCE=1 mvn -pl superagent-storage -am test \
  -Dsurefire.failIfNoSpecifiedTests=false \
  -Dtest=MysqlGatewayLedgerConcurrencyIT,MysqlAnalyticsSchemaUpgradeAcceptanceIT,MysqlGatewayLedgerAcceptanceIT \
  -Dgateway.mysql.concurrency.threads=24 -Dgateway.mysql.concurrency.waves=8

SUPERAGENT_CLICKHOUSE_ACCEPTANCE=1 mvn -pl superagent-storage -am test \
  -Dsurefire.failIfNoSpecifiedTests=false -Dtest=ClickHouseUsageUpgradeAcceptanceIT
# or: bash scripts/gateway-clickhouse-docker-drill.sh

python3 scripts/gateway-long-soak.py --minutes 5 --live-turns 3
```

## Residual

- Multi-hour soak (`--minutes 180+`) and paid multi-vendor G0 re-probe.
- Re-run live soak after clearing in-JVM model hop to refresh the live companion with HEAD script.
- Optional cleanup: `docker stop/rm sa-clickhouse-drill`.
