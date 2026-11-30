# Model gateway · local integration acceptance

| Field | Value |
| --- | --- |
| Date | 2026-11-29 |
| Branch | `feat/model-gateway` |
| HEAD | `990dd96` (+ local acceptance / concurrency / soak artifacts) |
| Server | `scripts/run-local.sh` on `:18080` against MySQL `127.0.0.1:3306/superagent` |
| Org | `demo` / `demo` (password `SuperAgent2026!`) |
| Scope | Round-10 residuals: MySQL concurrency, analytics schema upgrade, long soak |
| Report | [`g0-evidence/gateway-long-soak-report.json`](g0-evidence/gateway-long-soak-report.json) |

## Pass line

- Soft managed DeepSeek: settle succeeds; balances conserve.
- Hard `hardQuotaClis=deepseek`: count failure → 0 outbound; success path settles.
- Same-turn float after exact B; new turn refused without prior attempt.
- beginSend-after deadline / known-unsent → CANCELLED + refund (not PENDING).
- True outbound failure → PENDING; reconcile can finish.
- No cross-tenant abort/refund.
- Concurrent abort/settle under load conserves ledger; tight-budget reserve ≤1 outbound.
- Analytics schema upgrade adds missing columns idempotently.
- Long soak: unit + concurrency waves + live soft turns conserve.

## Checklist

| # | Case | How | Result | Notes |
| --- | --- | --- | --- | --- |
| A0 | Regression suite | `ReviewEighth/Ninth` + metering + UpstreamProxy* | ✅ | 10 gateway + 23 storage tests |
| A1 | Meta up | `curl /api/v1/meta` | ✅ | |
| A2–A6 | Soft/hard DeepSeek paths | prior pass | ✅ | see earlier notes |
| A7–A12 | Float / abort / reconcile / UI / tenant | MySQL IT + IronBee | ✅ | unique company ids |
| A13 | MySQL concurrent abort/settle | `MysqlGatewayLedgerConcurrencyIT` | ✅ | 24 threads × 290 waves; conserved |
| A14 | Concurrent tight budget | same IT: 20×R=60 on B=100 | ✅ | 1 ok + 19 `QUOTA_INSUFFICIENT` |
| A15 | Analytics schema upgrade | `MysqlAnalyticsSchemaUpgradeAcceptanceIT` | ✅ | legacy table → ALTER; 2nd boot no-op |
| A16 | ClickHouse DDL contract | `ClickHouseUsageDdlContractTest` | ✅ | MergeTree + columns |
| A17 | ClickHouse live upgrade | `scripts/gateway-clickhouse-docker-drill.sh` | ✅ | 2026-11-30 `ClickHouseUsageUpgradeAcceptanceIT` + DDL contract; BUILD SUCCESS; container `sa-clickhouse-drill` |
| A18 | Long soak | `scripts/gateway-long-soak.py` | ✅ | 290 concurrency waves + 8/8 live soft DeepSeek |

## Environment notes

- **Sandbox**: Cursor sandbox breaks Mockito MockMaker and cannot kill `:18080`; run soak/gateway tests unsandboxed.
- **QUOTA_EXHAUSTED**: new turns refuse when `settled+reserved ≥ baseQuota` even if `available` was raised by hand — raise `base_quota` (or reclaim settled) before live soak.
- **Model pass-over**: a failed deepseek-flash reserve triggers a 10‑minute hop to grok; clear by waiting or restarting the server.
- **ClickHouse**: Live upgrade drill passed via Docker (`sa-clickhouse-drill` on `:8123`). Cursor’s agent sandbox cannot open `docker.sock`; host Terminal required for the docker step.

## How to re-run

```bash
SUPERAGENT_MYSQL_ACCEPTANCE=1 mvn -pl superagent-storage -am test \
  -Dsurefire.failIfNoSpecifiedTests=false \
  -Dtest=MysqlGatewayLedgerConcurrencyIT,MysqlAnalyticsSchemaUpgradeAcceptanceIT,MysqlGatewayLedgerAcceptanceIT \
  -Dgateway.mysql.concurrency.threads=24 -Dgateway.mysql.concurrency.waves=8

# ClickHouse (Docker Desktop must be running; run outside Cursor sandbox):
bash scripts/gateway-clickhouse-docker-drill.sh

python3 scripts/gateway-long-soak.py --minutes 12 --live-turns 10
# extend: --minutes 180 --live-turns 50
```

## Residual

- Multi-hour soak beyond the scripted window (`--minutes 180+`).
- Paid multi-vendor G0 re-probe.
- Optional cleanup: `docker stop/rm sa-clickhouse-drill` when finished.
