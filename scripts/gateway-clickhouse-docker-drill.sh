#!/usr/bin/env bash
# Start ClickHouse via Docker Desktop and run the analytics upgrade acceptance IT.
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
NAME="${SUPERAGENT_CH_CONTAINER:-sa-clickhouse-drill}"
IMG="${SUPERAGENT_CH_IMAGE:-clickhouse/clickhouse-server:24.8}"
HTTP_PORT="${SUPERAGENT_CH_HTTP_PORT:-8123}"
NATIVE_PORT="${SUPERAGENT_CH_NATIVE_PORT:-9000}"

if ! docker info >/dev/null 2>&1; then
  echo "Docker engine not reachable. Open Docker Desktop, wait until it is running, then re-run." >&2
  exit 2
fi

if ! docker ps --format '{{.Names}}' | grep -qx "$NAME"; then
  if docker ps -a --format '{{.Names}}' | grep -qx "$NAME"; then
    docker start "$NAME" >/dev/null
  else
    echo "Pulling/starting $IMG as $NAME …"
    docker run -d --name "$NAME" \
      -p "${HTTP_PORT}:8123" -p "${NATIVE_PORT}:9000" \
      -e CLICKHOUSE_DB=default \
      -e CLICKHOUSE_DEFAULT_ACCESS_MANAGEMENT=1 \
      "$IMG" >/dev/null
  fi
fi

echo -n "Waiting for ClickHouse on :${HTTP_PORT} "
for i in $(seq 1 60); do
  if curl -fsS "http://127.0.0.1:${HTTP_PORT}/?query=SELECT%201" >/dev/null 2>&1; then
    echo "OK"
    break
  fi
  echo -n "."
  sleep 2
  if [[ "$i" -eq 60 ]]; then
    echo " timeout" >&2
    docker logs "$NAME" 2>&1 | tail -40 >&2
    exit 3
  fi
done

export SUPERAGENT_CLICKHOUSE_ACCEPTANCE=1
export SUPERAGENT_CLICKHOUSE_URL="jdbc:ch://127.0.0.1:${HTTP_PORT}/default?compress=0"
export SUPERAGENT_CLICKHOUSE_HTTP="http://127.0.0.1:${HTTP_PORT}"
cd "$ROOT"
mvn -pl superagent-storage -am test \
  -Dsurefire.failIfNoSpecifiedTests=false \
  -Dtest=ClickHouseUsageUpgradeAcceptanceIT,ClickHouseUsageDdlContractTest

echo
echo "ClickHouse upgrade drill OK"
echo "Container left running: docker stop/rm $NAME when done"
