#!/bin/sh
# Runs SuperAgent in the foreground (the container's main process), with its embedded Worker: the release's config/ overrides the jar's
# defaults, relative paths such as ./data resolve against /app, and the log goes to stdout as well as logs/.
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
# shellcheck disable=SC2086 # JAVA_OPTS is a list of options
exec java $JAVA_OPTS \
  -XX:+HeapDumpOnOutOfMemoryError -XX:HeapDumpPath=/app/logs \
  -Dlogging.file.name=/app/logs/superagent.log \
  -jar /app/libs/superagent.jar \
  --spring.config.additional-location=optional:file:/app/config/ \
  "$@"
