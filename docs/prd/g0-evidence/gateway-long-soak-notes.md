# Gateway long-soak · manual append notes

These notes are **not** produced by `scripts/gateway-long-soak.py`. Machine JSON lives in
`gateway-long-soak-report.json` (and dated companions). Every machine file must carry
`produced_by: scripts/gateway-long-soak.py`.

| Date (local) | Source | Note |
| --- | --- | --- |
| 2026-11-29 | prior host run (hand summary) | Soft DeepSeek live turns succeeded after raising `base_quota` above `settled`. Archived as `gateway-long-soak-report.hand-summary-2026-11-29.json` — **not** script output; superseded for provenance. |
| 2026-11-30 12:10Z+8 | `scripts/gateway-long-soak.py --skip-unit --minutes 1.5 --live-turns 3` | Prior live-only authentic run (pre N01/N02 attribution). |
| 2026-11-30 12:13Z+8 | `scripts/gateway-long-soak.py --skip-unit --minutes 2 --live-turns 0` | Prior concurrency-only authentic run (81 waves). |
| 2026-11-30 | `scripts/gateway-clickhouse-docker-drill.sh` | Live ClickHouse upgrade IT passed. Container: `sa-clickhouse-drill`. Host Terminal required (Cursor sandbox cannot open `docker.sock`). |
| 2026-11-30 | R14 / Round-11 | I-1/I-2/I-3 + M01/M02/M03 soak gates and CH read dedup. |
| 2026-11-30 16:11+8 | Round-12 N01/N02 + live refresh | `run-local.sh` with new jar; `gateway-long-soak.py --skip-unit --minutes 1 --live-turns 3`: 2 waves + 3/3 live, each `turnId`→SETTLED attempt, conserved via attempt-scoped ledger. Refreshed `gateway-long-soak-report.json` and `gateway-long-soak-report.live-ok-2026-11-30.json`. Offline gates 15. |
| 2026-11-30 | Round-13 O01 | `my_ledger` batches attempt/operation query params under 6KB; merge dedupes `(operationId,entryNo)`; failed batches / live failures still write diagnostic report JSON. |

## IT gating (I-3)

Default `mvn test` skips gated ITs unless:

```bash
SUPERAGENT_MYSQL_ACCEPTANCE=1      # MysqlGatewayLedger* / MysqlAnalytics*
SUPERAGENT_CLICKHOUSE_ACCEPTANCE=1 # ClickHouseUsageUpgradeAcceptanceIT
```

See `gateway-acceptance-it-evidence.md` and `docs/prd/model-gateway-integration-acceptance.md`.
