# Gateway long-soak · manual append notes

These notes are **not** produced by `scripts/gateway-long-soak.py`. Machine JSON lives in
`gateway-long-soak-report.json` (and dated companions). Every machine file must carry
`produced_by: scripts/gateway-long-soak.py`.

| Date (local) | Source | Note |
| --- | --- | --- |
| 2026-11-29 | prior host run (hand summary) | Soft DeepSeek live turns succeeded after raising `base_quota` above `settled`. Archived as `gateway-long-soak-report.hand-summary-2026-11-29.json` — **not** script output; superseded for provenance. |
| 2026-11-30 12:10Z+8 | `scripts/gateway-long-soak.py --skip-unit --minutes 1.5 --live-turns 3` | Authentic live: 3/3 exact-token soft DeepSeek; conserved. File: `gateway-long-soak-report.live-ok-2026-11-30.json`. |
| 2026-11-30 12:13Z+8 | `scripts/gateway-long-soak.py --skip-unit --minutes 2 --live-turns 0` | Authentic concurrency: 81 waves × 24 threads; BUILD SUCCESS packs. File: `gateway-long-soak-report.json` (canonical). |
| 2026-11-30 | `scripts/gateway-clickhouse-docker-drill.sh` | Live ClickHouse upgrade IT passed. Container: `sa-clickhouse-drill`. Host Terminal required (Cursor sandbox cannot open `docker.sock`). |
| 2026-11-30 | R14 remediation | I-1 `sendAsync` sync reject → `abortUnsent`; I-2 exact-token SSE gate; I-3 H2 `concurrentAbortVersusSettleConservesBalance` + `gateway-acceptance-it-evidence.md`. Later live retries hit in-JVM model hop to grok (no key) — clear by server restart; I-2 correctly failed those runs. |
| 2026-11-30 | Round-11 M01/M02/M03 | Soak gates: `done` payload exact match (not substring); live conservation requires ledger-attributed deltas + SETTLE; `JdbcUsageStore` read-path ROW_NUMBER dedup; offline `scripts/test_gateway_long_soak_gates.py` (12); CH IT re-run on `sa-clickhouse-drill`. |

## IT gating (I-3)

Default `mvn test` skips gated ITs unless:

```bash
SUPERAGENT_MYSQL_ACCEPTANCE=1      # MysqlGatewayLedger* / MysqlAnalytics*
SUPERAGENT_CLICKHOUSE_ACCEPTANCE=1 # ClickHouseUsageUpgradeAcceptanceIT
```

See `gateway-acceptance-it-evidence.md` and `docs/prd/model-gateway-integration-acceptance.md`.
