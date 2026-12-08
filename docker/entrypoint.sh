#!/bin/sh
# Runs SuperAgent in the foreground (the container's main process), with its embedded Worker: the release's config/ overrides the jar's
# defaults, relative paths such as ./data resolve against /app, and the log goes to stdout as well as logs/.
#
# The image carries its own MySQL, so `docker run` alone is a working install: on the first start the entrypoint
# makes the data directory, the `superagent` database and its account, then starts the server against it. Point
# SUPERAGENT_STORAGE_MYSQL_URL at another database (or set SUPERAGENT_EMBEDDED_DB=0) to use that one instead.
set -e
cd /app
# "worker": this container is a Worker for a control plane elsewhere (SUPERAGENT_CONTROL_URL, SUPERAGENT_WORKER_TOKEN),
# not the server. Its credential is kept in /app/data/worker after the first start.
if [ "${1:-}" = worker ]; then
  shift
  # shellcheck disable=SC2086 # JAVA_OPTS is a list of options
  exec java $JAVA_OPTS -jar /app/libs/superagent-worker.jar --data-dir /app/data/worker \
    --name "${SUPERAGENT_WORKER_NAME:-$(hostname)}" --sandbox "${SUPERAGENT_SANDBOX_MODE:-auto}" "$@"
fi
export SUPERAGENT_WORKER_BINARY="${SUPERAGENT_WORKER_BINARY:-/app/libs/superagent-worker.jar}"

log() { echo "[entrypoint] $*"; }

runs_on_external_db() {
  [ -n "${SUPERAGENT_STORAGE_MYSQL_URL:-}" ] || [ "${SUPERAGENT_EMBEDDED_DB:-1}" = "0" ]
}

# 32 hex characters from the kernel, no external tool needed.
random_hex() {
  od -An -N16 -tx1 /dev/urandom | tr -d ' \n'
}

# The embedded database: started before the server, stopped with it.
if ! runs_on_external_db; then
  # sbin is not on every PATH; the server and its clients are called by their own paths.
  MYSQLD=/usr/sbin/mysqld
  MYSQL=/usr/bin/mysql
  MYSQLADMIN=/usr/bin/mysqladmin
  DATADIR=/app/data/mysql
  SOCKET="$DATADIR/mysqld.sock"
  ENV_FILE=/app/data/mysql.env
  mkdir -p "$DATADIR" /app/logs

  if [ ! -f "$ENV_FILE" ]; then
    # Generated once, kept with the data it belongs to; only this container can read it.
    umask 077
    printf 'MYSQL_PASSWORD=%s\n' "$(random_hex)" > "$ENV_FILE"
  fi
  # shellcheck disable=SC1090 # a file this entrypoint wrote
  . "$ENV_FILE"
  : "${MYSQL_PASSWORD:?no password in the embedded database password file}"

  if [ ! -d "$DATADIR/mysql" ]; then
    log "first start: making the database in $DATADIR"
    "$MYSQLD" --initialize-insecure --datadir="$DATADIR" --character-set-server=utf8mb4 \
      --collation-server=utf8mb4_unicode_ci 2>> /app/logs/mysql.err \
      || { log "the database could not be initialized:"; tail -n 40 /app/logs/mysql.err; exit 1; }
  fi

  log "starting the database"
  "$MYSQLD" --datadir="$DATADIR" --socket="$SOCKET" --pid-file="$DATADIR/mysqld.pid" \
    --bind-address=127.0.0.1 --port=3306 --skip-name-resolve --mysqlx=OFF --secure-file-priv=NULL \
    --character-set-server=utf8mb4 --collation-server=utf8mb4_unicode_ci \
    --log-error=/app/logs/mysql.err &
  MYSQLD_PID=$!

  stop_db() {
    # shellcheck disable=SC2086 # MYSQL_PID may be empty before mysqld is up
    kill -TERM $MYSQLD_PID 2>/dev/null || true
    wait $MYSQLD_PID 2>/dev/null || true
  }

  ready=""
  i=0
  while [ $i -lt 90 ]; do
    if "$MYSQLADMIN" --socket="$SOCKET" --user=root ping > /dev/null 2>&1; then ready=1; break; fi
    if ! kill -0 "$MYSQLD_PID" 2>/dev/null; then break; fi
    i=$((i + 1))
    sleep 1
  done
  if [ -z "$ready" ]; then
    log "the database did not come up:"
    tail -n 40 /app/logs/mysql.err
    stop_db
    exit 1
  fi

  # Idempotent: the database and its account exist after the first start; later starts only confirm them.
  # The root account stays socket-only and bind-address keeps 3306 inside this container.
  "$MYSQL" --socket="$SOCKET" --user=root <<SQL
CREATE DATABASE IF NOT EXISTS superagent CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;
CREATE USER IF NOT EXISTS 'superagent'@'127.0.0.1' IDENTIFIED BY '${MYSQL_PASSWORD}';
GRANT ALL PRIVILEGES ON superagent.* TO 'superagent'@'127.0.0.1';
FLUSH PRIVILEGES;
SQL

  export SUPERAGENT_STORAGE_MYSQL_URL="${SUPERAGENT_STORAGE_MYSQL_URL:-jdbc:mysql://127.0.0.1:3306/superagent?connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true}"
  export SUPERAGENT_STORAGE_MYSQL_USERNAME="${SUPERAGENT_STORAGE_MYSQL_USERNAME:-superagent}"
  export SUPERAGENT_STORAGE_MYSQL_PASSWORD="${SUPERAGENT_STORAGE_MYSQL_PASSWORD:-$MYSQL_PASSWORD}"

  stop_all() {
    log "stopping"
    # shellcheck disable=SC2086
    [ -n "${APP_PID:-}" ] && kill -TERM "$APP_PID" 2>/dev/null || true
    # shellcheck disable=SC2086
    [ -n "${APP_PID:-}" ] && wait "$APP_PID" 2>/dev/null || true
    stop_db
    exit 0
  }
  trap stop_all TERM INT
fi

# shellcheck disable=SC2086 # JAVA_OPTS is a list of options
java $JAVA_OPTS \
  -XX:+HeapDumpOnOutOfMemoryError -XX:HeapDumpPath=/app/logs \
  -Dlogging.file.name=/app/logs/superagent.log \
  -jar /app/libs/superagent.jar \
  --spring.config.additional-location=optional:file:/app/config/ \
  "$@" &
APP_PID=$!

STATUS=0
wait "$APP_PID" || STATUS=$?
if ! runs_on_external_db; then
  log "the server stopped; stopping the database"
  stop_db
fi
exit "$STATUS"
