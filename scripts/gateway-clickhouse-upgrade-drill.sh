#!/usr/bin/env bash
# ClickHouse analytics upgrade drill. Requires a reachable CH on :8123 (or SUPERAGENT_CLICKHOUSE_URL).
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
export SUPERAGENT_CLICKHOUSE_ACCEPTANCE=1
export SUPERAGENT_CLICKHOUSE_URL="${SUPERAGENT_CLICKHOUSE_URL:-jdbc:ch://127.0.0.1:8123/default?compress=0}"

if ! curl -fsS "${SUPERAGENT_CLICKHOUSE_HTTP:-http://127.0.0.1:8123}/?query=SELECT%201" >/dev/null 2>&1; then
  echo "ClickHouse HTTP :8123 not reachable." >&2
  if command -v docker >/dev/null 2>&1; then
    echo "Starting via scripts/gateway-clickhouse-docker-drill.sh …" >&2
    exec bash "$ROOT/scripts/gateway-clickhouse-docker-drill.sh"
  fi
  echo "Install tip: bash scripts/gateway-clickhouse-docker-drill.sh" >&2
  echo "Or: curl https://clickhouse.com/ | sh && ./clickhouse server" >&2
  exit 2
fi

cd "$ROOT"
mvn -pl superagent-storage -am test \
  -Dsurefire.failIfNoSpecifiedTests=false \
  -Dtest=ClickHouseUsageUpgradeAcceptanceIT,ClickHouseUsageDdlContractTest
echo "ClickHouse upgrade drill OK"
