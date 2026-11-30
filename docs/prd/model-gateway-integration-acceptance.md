# Model gateway · local integration acceptance

| Field | Value |
| --- | --- |
| Date | 2026-11-30 |
| Branch | `feat/model-gateway` |
| HEAD | R14 remediation atop `e08562c` (uncommitted — update this cell after commit) |
| Server | `scripts/run-local.sh` on `:18080` against MySQL `127.0.0.1:3306/superagent` |
| Org | `demo` / `demo` (password `SuperAgent2026!`) |
| Scope | Round-10 residuals + R14 fixes (I-1/I-2/I-3/C-1) |
| Report | [`g0-evidence/gateway-long-soak-report.json`](g0-evidence/gateway-long-soak-report.json) (81 concurrency waves, `produced_by` script) · live companion [`gateway-long-soak-report.live-ok-2026-11-30.json`](g0-evidence/gateway-long-soak-report.live-ok-2026-11-30.json) (3/3 exact-token) |
| Notes | [`g0-evidence/gateway-long-soak-notes.md`](g0-evidence/gateway-long-soak-notes.md) · [`g0-evidence/gateway-acceptance-it-evidence.md`](g0-evidence/gateway-acceptance-it-evidence.md) |

## Pass line

- Soft managed DeepSeek: settle succeeds; balances conserve.
- Hard `hardQuotaClis=deepseek`: count failure → 0 outbound; success path settles.
- Same-turn float after exact B; new turn refused without prior attempt.
- beginSend-after deadline / known-unsent → CANCELLED + refund (not PENDING).
- `sendAsync` sync reject after beginSend → `abortUnsent` (not PENDING) — R14 I-1.
- True outbound failure → PENDING; reconcile can finish.
- No cross-tenant abort/refund.
- Concurrent abort/settle under load conserves ledger (H2 default + MySQL gated); tight-budget reserve ≤1 outbound.
- Analytics schema upgrade adds missing columns idempotently.
- Long soak: script-written report with provenance + live soft turns conserve.

## Checklist

| # | Case | How | Result | Notes |
| --- | --- | --- | --- | --- |
| A0 | Regression suite | `ReviewEighth/Ninth/Tenth` + metering + UpstreamProxy* | ✅ | gateway Mockito outside sandbox; H2 metering 24 |
| A1 | Meta up | `curl /api/v1/meta` | ✅ | |
| A2–A6 | Soft/hard DeepSeek paths | prior pass | ✅ | see earlier notes |
| A7–A12 | Float / abort / reconcile / UI / tenant | MySQL IT + IronBee | ✅ | unique company ids |
| A13 | MySQL concurrent abort/settle | `MysqlGatewayLedgerConcurrencyIT` | ✅ | gated; evidence in `gateway-acceptance-it-evidence.md`; H2 sink in `GatewayMeteringTest` |
| A14 | Concurrent tight budget | same IT | ✅ | 1 ok + 19 `QUOTA_INSUFFICIENT` |
| A15 | Analytics schema upgrade | `MysqlAnalyticsSchemaUpgradeAcceptanceIT` | ✅ | legacy table → ALTER; 2nd boot no-op |
| A16 | ClickHouse DDL contract | `ClickHouseUsageDdlContractTest` | ✅ | MergeTree + columns |
| A17 | ClickHouse live upgrade | `scripts/gateway-clickhouse-docker-drill.sh` | ✅ | 2026-11-30; notes file |
| A18 | Long soak | `scripts/gateway-long-soak.py` | ✅ | script JSON + live companion; exact-token gate (I-2); hand-summary archived separately |

## Environment notes

- **Sandbox**: Cursor sandbox breaks Mockito MockMaker and cannot kill `:18080`; run soak/gateway tests unsandboxed (`required_permissions: all` / host Terminal).
- **QUOTA_EXHAUSTED**: new turns refuse when `settled+reserved ≥ baseQuota` even if `available` was raised by hand — raise `base_quota` (or reclaim settled) before live soak.
- **Model pass-over**: a failed deepseek-flash reserve triggers a 10‑minute hop to grok; clear by waiting or restarting the server.
- **ClickHouse**: Live upgrade drill passed via Docker (`sa-clickhouse-drill` on `:8123`). Cursor’s agent sandbox cannot open `docker.sock`; host Terminal required for the docker step.
- **Evidence provenance**: only `gateway-long-soak-report.json` from the script is authoritative; hand summaries / CH notes live in `gateway-long-soak-notes.md`.

## How to re-run

```bash
SUPERAGENT_MYSQL_ACCEPTANCE=1 mvn -pl superagent-storage -am test \
  -Dsurefire.failIfNoSpecifiedTests=false \
  -Dtest=MysqlGatewayLedgerConcurrencyIT,MysqlAnalyticsSchemaUpgradeAcceptanceIT,MysqlGatewayLedgerAcceptanceIT \
  -Dgateway.mysql.concurrency.threads=24 -Dgateway.mysql.concurrency.waves=8

# ClickHouse (Docker Desktop must be running; run outside Cursor sandbox):
bash scripts/gateway-clickhouse-docker-drill.sh

# Soak: leave wall time after live-turn reserve (45s × turns) for concurrency waves
python3 scripts/gateway-long-soak.py --minutes 5 --live-turns 3
# extend: --minutes 180 --live-turns 50
```

## Residual

- Multi-hour soak beyond the scripted window (`--minutes 180+`).
- Paid multi-vendor G0 re-probe.
- Optional cleanup: `docker stop/rm sa-clickhouse-drill` when finished.
- R14 minors (optional): precheck cost channel tightening, cancel/abortUnsent lock symmetry comments.
