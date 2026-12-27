#!/usr/bin/env bash
# Start, stop and check the seven Concord processes on your machine (M10).
# Needs: Java 21+, the jars built by ./mvnw clean install, and docker compose up -d (MySQL + Kafka) running.
# Works in bash on Linux/macOS and in Git Bash on Windows.
#
#   scripts/concord.sh start            start all seven (auth, order, inventory, payment, notification, admin, gateway)
#   scripts/concord.sh stop payment     stop one (or several) by name; with no name, stop all
#   scripts/concord.sh start payment    start it again
#   scripts/concord.sh status           which ones answer /actuator/health
#
# Reads .env for SERVICE_DB_PASSWORD (and MYSQL_PORT / KAFKA_PORT / GATEWAY_PORT if you changed them).
# Logs and process ids go to logs/ (git ignores it). JAVA_OPTS is passed to every JVM, e.g. JAVA_OPTS=-Xmx384m.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"
LOGS="$ROOT/logs"
mkdir -p "$LOGS"

env_value() { # value of KEY in .env, without quotes or a Windows line ending; empty if absent
  [ -f .env ] || return 0
  grep -E "^$1=" .env | tail -n 1 | cut -d= -f2- | tr -d '\r"' || true
}

SERVICE_DB_PASSWORD="${SERVICE_DB_PASSWORD:-$(env_value SERVICE_DB_PASSWORD)}"
if [ -z "$SERVICE_DB_PASSWORD" ]; then
  echo "SERVICE_DB_PASSWORD not found: copy .env.example to .env first (cp .env.example .env)" >&2
  exit 1
fi
MYSQL_PORT="${MYSQL_PORT:-$(env_value MYSQL_PORT)}"; MYSQL_PORT="${MYSQL_PORT:-3307}"
KAFKA_PORT="${KAFKA_PORT:-$(env_value KAFKA_PORT)}"; KAFKA_PORT="${KAFKA_PORT:-9094}"
GATEWAY_PORT="${GATEWAY_PORT:-$(env_value GATEWAY_PORT)}"; GATEWAY_PORT="${GATEWAY_PORT:-8080}"
export SERVICE_DB_PASSWORD
export DB_PORT="$MYSQL_PORT"
export KAFKA_BOOTSTRAP="localhost:$KAFKA_PORT"
export GATEWAY_URL="http://localhost:$GATEWAY_PORT" # the admin service checks the gateway's health here

ALL="auth order inventory payment notification admin gateway"

module() { case "$1" in gateway) echo gateway ;; *) echo "$1-service" ;; esac; }
port() {
  case "$1" in
    order) echo 8081 ;; inventory) echo 8082 ;; payment) echo 8083 ;; notification) echo 8084 ;;
    auth) echo 8085 ;; admin) echo 8086 ;; gateway) echo "$GATEWAY_PORT" ;;
    *) echo "unknown service '$1' (one of: $ALL)" >&2; exit 1 ;;
  esac
}
healthy() { curl -fs "http://localhost:$(port "$1")/actuator/health" 2>/dev/null | grep -q '"UP"'; }

start_one() {
  local svc="$1" mod jar
  mod="$(module "$svc")"
  jar="$(ls "$mod"/target/"$mod"-*.jar 2>/dev/null | grep -v -- '-plain\.jar$' | head -n 1 || true)"
  if [ -z "$jar" ]; then echo "$mod: no jar in $mod/target; run ./mvnw clean install first" >&2; exit 1; fi
  if healthy "$svc"; then echo "$svc: already running on $(port "$svc")"; return; fi
  # shellcheck disable=SC2086
  nohup java ${JAVA_OPTS:-} -jar "$jar" --server.port="$(port "$svc")" > "$LOGS/$svc.log" 2>&1 &
  echo $! > "$LOGS/$svc.pid"
  echo "$svc: starting on $(port "$svc") (log: logs/$svc.log)"
}

stop_one() {
  local svc="$1" pid
  [ -f "$LOGS/$svc.pid" ] || { echo "$svc: not started by this script"; return; }
  pid="$(cat "$LOGS/$svc.pid")"
  kill "$pid" 2>/dev/null && echo "$svc: stopped (pid $pid)" || echo "$svc: was not running"
  rm -f "$LOGS/$svc.pid"
}

wait_healthy() {
  local svc deadline=$((SECONDS + 120))
  for svc in "$@"; do
    until healthy "$svc"; do
      if [ $SECONDS -ge $deadline ]; then echo "$svc: not healthy after 120 s, see logs/$svc.log" >&2; exit 1; fi
      sleep 1
    done
    echo "$svc: UP"
  done
}

cmd="${1:-status}"; shift || true
names="${*:-$ALL}"
for n in $names; do port "$n" > /dev/null; done # reject unknown names before doing anything

case "$cmd" in
  start)  for n in $names; do start_one "$n"; done
          # shellcheck disable=SC2086
          wait_healthy $names ;;
  stop)   for n in $names; do stop_one "$n"; done ;;
  status) for n in $names; do
            if healthy "$n"; then echo "$n: UP on $(port "$n")"; else echo "$n: down"; fi
          done ;;
  *) echo "usage: scripts/concord.sh start|stop|status [service ...]" >&2; exit 1 ;;
esac
