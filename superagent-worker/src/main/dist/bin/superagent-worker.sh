#!/usr/bin/env bash
# A SuperAgent Worker on this machine: it connects to the control plane and runs the agent CLIs for it.
#   bin/superagent-worker.sh run     in the foreground (systemd, containers)
#   bin/superagent-worker.sh start   in the background; refuses if already running
#   bin/superagent-worker.sh stop    stop it (graceful, then kill)
# Settings: config/worker.env (the control plane's address, the registration token for the first start, ...).
set -u

APP_HOME="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
APP_JAR="$APP_HOME/libs/superagent-worker.jar"
PID_FILE="$APP_HOME/logs/worker.pid"
CONSOLE_LOG="$APP_HOME/logs/worker.out"
cd "$APP_HOME" || exit 1
mkdir -p "$APP_HOME/logs" "$APP_HOME/data"

# KEY=value lines (comments and blank lines skipped; quotes around a value removed), read as text rather than run, so a
# value may hold & or ? (a MySQL URL does). An empty value sets nothing, and values already in the environment win.
load_env() {
  local line key value from_file=" "
  [ -f "$1" ] || return 0
  while IFS= read -r line || [ -n "$line" ]; do
    line="${line%$'\r'}"
    [[ "$line" =~ ^[[:space:]]*([A-Za-z_][A-Za-z0-9_]*)[[:space:]]*=(.*)$ ]] || continue
    key="${BASH_REMATCH[1]}"
    value="${BASH_REMATCH[2]}"
    value="${value#"${value%%[![:space:]]*}"}"
    value="${value%"${value##*[![:space:]]}"}"
    if [[ "$value" =~ ^\"(.*)\"$ || "$value" =~ ^\'(.*)\'$ ]]; then value="${BASH_REMATCH[1]}"; fi
    [ -n "$value" ] || continue
    # The environment wins over the file; within the file, a later line over an earlier one.
    if [ -z "${!key:-}" ] || [[ "$from_file" == *" $key "* ]]; then
      export "$key=$value"
      from_file="$from_file$key "
    fi
  done < "$1"
  return 0
}
load_env "$APP_HOME/config/worker.env"
STOP_TIMEOUT="${STOP_TIMEOUT:-150}" # a run going on when it stops is the control plane's to resume elsewhere

running_pid() {
  local pid
  pid="$(cat "$PID_FILE" 2>/dev/null)"
  if [ -n "$pid" ] && kill -0 "$pid" 2>/dev/null && ps -p "$pid" -o command= 2>/dev/null | grep -q "$APP_JAR"; then
    echo "$pid"
    return 0
  fi
  # It updates itself (a new release from the control plane) as a new process: found by its command line then.
  pid="$(pgrep -f -- "-jar $APP_JAR" 2>/dev/null | head -n 1)"
  if [ -n "$pid" ]; then
    echo "$pid" > "$PID_FILE"
    echo "$pid"
  fi
}

command_line() {
  if [ -n "${JAVA_HOME:-}" ] && [ -x "$JAVA_HOME/bin/java" ]; then JAVA="$JAVA_HOME/bin/java"; else JAVA="$(command -v java || true)"; fi
  if [ -z "$JAVA" ]; then
    echo "Java not found. Install Java 21+ or set JAVA_HOME (in config/worker.env)." >&2
    exit 1
  fi
  if [ -z "${SUPERAGENT_CONTROL_URL:-}" ]; then
    echo "SUPERAGENT_CONTROL_URL isn't set: put the control plane's address in config/worker.env." >&2
    exit 1
  fi
  # shellcheck disable=SC2206 # JAVA_OPTS is a list of options
  cmd=("$JAVA" ${JAVA_OPTS:-} -jar "$APP_JAR" --data-dir "$APP_HOME/data"
    --name "${SUPERAGENT_WORKER_NAME:-$(hostname)}" --sandbox "${SUPERAGENT_SANDBOX_MODE:-auto}"
    --cli-login-all-companies "${SUPERAGENT_CLI_LOGIN_ALL_COMPANIES:-false}")
  [ -n "${SUPERAGENT_WORKER_LABELS:-}" ] && cmd+=(--labels "$SUPERAGENT_WORKER_LABELS")
  [ -n "${SUPERAGENT_WORKER_CAPACITY:-}" ] && cmd+=(--capacity "$SUPERAGENT_WORKER_CAPACITY")
  [ -n "${SUPERAGENT_WORKSPACE_KEEP_DAYS:-}" ] && cmd+=(--workspace-keep-days "$SUPERAGENT_WORKSPACE_KEEP_DAYS")
  [ -n "${SUPERAGENT_AUTO_UPDATE:-}" ] && cmd+=(--auto-update "$SUPERAGENT_AUTO_UPDATE")
  return 0
}

case "${1:-}" in
  run)
    command_line
    exec "${cmd[@]}"
    ;;
  start)
    if [ -n "$(running_pid)" ]; then
      echo "The Worker is already running (pid $(running_pid))."
      exit 1
    fi
    command_line
    cmd+=(--log-file "$CONSOLE_LOG") # its own, so what it logs goes on there after it updates itself
    echo "==== $(date '+%Y-%m-%d %H:%M:%S') start ====" >> "$CONSOLE_LOG"
    if command -v setsid >/dev/null 2>&1; then
      setsid "${cmd[@]}" >> "$CONSOLE_LOG" 2>&1 < /dev/null &
    else
      "${cmd[@]}" >> "$CONSOLE_LOG" 2>&1 < /dev/null &
    fi
    echo $! > "$PID_FILE"
    sleep 3
    if ! kill -0 "$(cat "$PID_FILE")" 2>/dev/null; then
      echo "The Worker exited at once. Last log lines ($CONSOLE_LOG):" >&2
      tail -n 20 "$CONSOLE_LOG" >&2
      rm -f "$PID_FILE"
      exit 1
    fi
    echo "Worker started (pid $(cat "$PID_FILE")); the control plane's Workers page shows it once it's connected."
    ;;
  stop)
    pid="$(running_pid)"
    if [ -z "$pid" ]; then
      echo "The Worker is not running."
      rm -f "$PID_FILE"
      exit 0
    fi
    kill -TERM "$pid"
    for _ in $(seq 1 "$STOP_TIMEOUT"); do
      kill -0 "$pid" 2>/dev/null || break
      sleep 1
    done
    kill -0 "$pid" 2>/dev/null && kill -KILL "$pid"
    rm -f "$PID_FILE"
    echo "Worker stopped."
    ;;
  *)
    echo "Usage: $0 run|start|stop" >&2
    exit 2
    ;;
esac
