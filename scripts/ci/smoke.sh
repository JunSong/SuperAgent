#!/usr/bin/env bash
# Smoke test: prepare PostgreSQL, start the packaged superagent-server jar and wait until /api/v1/meta answers 200.
#
# Env: PG_CONTAINER   docker container running PostgreSQL (psql runs inside it); when unset, psql connects to
#                     PG_HOST:PG_PORT (default 127.0.0.1:5432) as PG_ADMIN_USER (default postgres)
#      SMOKE_PORT     server port (default 18080)
#      SMOKE_TIMEOUT  seconds to wait for /api/v1/meta (default 240)
#      SMOKE_LOG_DIR  where server.log and data/ go (default <repo>/smoke-logs)
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
PORT="${SMOKE_PORT:-18080}"
TIMEOUT="${SMOKE_TIMEOUT:-240}"
LOG_DIR="${SMOKE_LOG_DIR:-$ROOT/smoke-logs}"
LOG="$LOG_DIR/server.log"
WORK_DIR="$LOG_DIR/work"
mkdir -p "$LOG_DIR" "$WORK_DIR"

psql_admin() {
  local db="$1"
  shift
  if [ -n "${PG_CONTAINER:-}" ]; then
    # -i: the DO block is fed on stdin; without it psql gets an empty script and the role is never created.
    docker exec -i "$PG_CONTAINER" psql -U "${PG_ADMIN_USER:-postgres}" -d "$db" -v ON_ERROR_STOP=1 "$@"
  else
    psql -h "${PG_HOST:-127.0.0.1}" -p "${PG_PORT:-5432}" -U "${PG_ADMIN_USER:-postgres}" -d "$db" -v ON_ERROR_STOP=1 "$@"
  fi
}

echo "smoke: preparing PostgreSQL (role superagent, database superagent, extension vector)"
psql_admin postgres > /dev/null <<'SQL'
DO $$
BEGIN
  IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'superagent') THEN
    CREATE ROLE superagent LOGIN CREATEDB;
  ELSE
    ALTER ROLE superagent LOGIN CREATEDB;
  END IF;
END
$$;
SQL
if [ -z "$(psql_admin postgres -tAc "SELECT 1 FROM pg_database WHERE datname = 'superagent'")" ]; then
  psql_admin postgres -c "CREATE DATABASE superagent OWNER superagent" > /dev/null
fi
psql_admin superagent -c "CREATE EXTENSION IF NOT EXISTS vector" > /dev/null

jar="$(ls -1t "$ROOT"/superagent-server/target/superagent-server-*.jar 2>/dev/null | grep -v -e '-sources' -e '\.original$' | head -n 1 || true)"
if [ -z "$jar" ]; then
  echo "smoke: no executable jar in superagent-server/target (run mvn package first)" >&2
  exit 1
fi
worker="$(ls -1t "$ROOT"/superagent-worker/target/superagent-worker-*-exec.jar 2>/dev/null | head -n 1 || true)"

export SUPERAGENT_STORAGE_PG_URL="${SUPERAGENT_STORAGE_PG_URL:-jdbc:postgresql://${PG_HOST:-127.0.0.1}:${PG_PORT:-5432}/superagent}"
export SUPERAGENT_STORAGE_PG_USERNAME="${SUPERAGENT_STORAGE_PG_USERNAME:-superagent}"
export SUPERAGENT_STORAGE_PG_PASSWORD="${SUPERAGENT_STORAGE_PG_PASSWORD:-}"

args=(
  "--server.port=$PORT"
  "--superagent.worker.embedded=false"
  "--superagent.knowledge.builtin-embedding.enabled=false"
  "--superagent.worker.local.roots=$ROOT"
)
if [ -n "$worker" ]; then
  args+=("--superagent.worker.binary=$worker")
fi

cd "$WORK_DIR"
echo "smoke: starting $jar on port $PORT (log: $LOG)"
# shellcheck disable=SC2086 # JAVA_OPTS is a list of options
java ${JAVA_OPTS:-} -jar "$jar" "${args[@]}" > "$LOG" 2>&1 &
SERVER_PID=$!

cleanup() {
  if kill -0 "$SERVER_PID" 2>/dev/null; then
    kill -TERM "$SERVER_PID" 2>/dev/null || true
    for _ in $(seq 1 30); do
      kill -0 "$SERVER_PID" 2>/dev/null || break
      sleep 1
    done
    kill -KILL "$SERVER_PID" 2>/dev/null || true
  fi
  wait "$SERVER_PID" 2>/dev/null || true
}
trap cleanup EXIT

url="http://127.0.0.1:$PORT/api/v1/meta"
deadline=$((SECONDS + TIMEOUT))
status=000
while [ "$SECONDS" -lt "$deadline" ]; do
  if ! kill -0 "$SERVER_PID" 2>/dev/null; then
    echo "smoke: server exited before $url answered" >&2
    break
  fi
  status="$(curl -sS -o "$LOG_DIR/meta.json" -w '%{http_code}' --max-time 5 "$url" 2>/dev/null || echo 000)"
  if [ "$status" = "200" ]; then
    echo "smoke: $url returned 200 after ${SECONDS}s"
    cat "$LOG_DIR/meta.json"
    echo
    exit 0
  fi
  sleep 2
done

echo "smoke: $url did not return 200 within ${TIMEOUT}s (last status: $status)" >&2
echo "smoke: ---- last 200 lines of $LOG ----" >&2
tail -n 200 "$LOG" >&2 || true
exit 1
