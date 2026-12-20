#!/usr/bin/env bash
# Shared by the failure drills (step 5.2, docs/failure-drills.md, runbook section 17). Source it, don't run it.
#
# A drill script: drill_begin "<title>" -> define restore() -> arm_restore -> the action -> watch_for <seconds> ->
# restore_now -> wait_recovered -> drill_end. restore() also runs on Ctrl+C or any error (trap), so a drill never
# leaves the VM broken. Every status line has the UTC time (for Grafana) and the seconds since the drill started.
# Read-only apart from the one container the drill stops, kills or recreates.

DRILLS_ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
ENV_FILE=${ENV_FILE:-/opt/flashsale/.env}
# shellcheck source=scripts/vm/lib.sh
. "$DRILLS_ROOT/scripts/vm/lib.sh"
compose() { compose_with "$DRILLS_ROOT" --env-file "$ENV_FILE" "$@"; }

DRILL_T0=0
RESTORE_DONE=0

utc() { date -u +%H:%M:%SZ; }
mark() { printf '  %s  +%4ss  %s\n' "$(utc)" "$(( $(date +%s) - DRILL_T0 ))" "$*"; }

drill_begin() { # <title>
  DRILL_T0=$(date +%s)
  log "$1"
  echo "  started $(date -u +%Y-%m-%dT%H:%M:%SZ) (note it: Grafana time range, performance notes)"
}

# The caller defines restore(); it must be safe to run when the action never happened.
restore_now() {
  if [ "$RESTORE_DONE" -eq 0 ]; then
    RESTORE_DONE=1
    mark "undoing the drill"
    restore
  fi
}
arm_restore() {
  trap restore_now EXIT
  trap 'echo; mark "interrupted"; exit 130' INT TERM
}

# Status of one service: running/healthy, running/starting, exited, missing ...
svc_state() { # <service>
  local id
  id=$(compose ps -aq "$1" 2>/dev/null || true)
  if [ -z "$id" ]; then
    echo missing
    return
  fi
  docker inspect -f '{{.State.Status}}{{if .State.Health}}/{{.State.Health.Status}}{{end}}' "$id" 2>/dev/null \
    || echo missing
}

# One line of database state. "oldest" = age in seconds of the oldest unsent outbox row (0 = none): under load new
# rows appear all the time, so "unsent = 0" is rare even when healthy; an old row means the relay is stuck.
db_counts() {
  local order payment o_unsent o_oldest pending abandoned p_unsent p_oldest
  order=$(compose exec -T postgres psql -X -qtA -F ' ' -U postgres -d order_db -c "
    SELECT (SELECT count(*) FROM outbox WHERE sent_at IS NULL),
           (SELECT coalesce(extract(epoch FROM now() - min(created_at))::int, 0) FROM outbox WHERE sent_at IS NULL),
           (SELECT count(*) FROM orders WHERE status = 'PENDING'),
           (SELECT count(*) FROM idempotency_keys
             WHERE status = 'IN_PROGRESS' AND updated_at < now() - interval '1 minute')" 2>/dev/null) \
    || { echo "db unreachable"; return; }
  payment=$(compose exec -T postgres psql -X -qtA -F ' ' -U postgres -d payment_db -c "
    SELECT count(*), coalesce(extract(epoch FROM now() - min(created_at))::int, 0)
    FROM outbox WHERE sent_at IS NULL" 2>/dev/null) \
    || { echo "db unreachable"; return; }
  read -r o_unsent o_oldest pending abandoned <<<"$order"
  read -r p_unsent p_oldest <<<"$payment"
  echo "order outbox unsent $o_unsent (oldest ${o_oldest}s), PENDING $pending, abandoned keys $abandoned," \
    "payment outbox unsent $p_unsent (oldest ${p_oldest}s)"
}

watch_for() { # <seconds> <service>...: one status line every 5 s
  local end=$(( $(date +%s) + $1 )) states s
  shift
  while [ "$(date +%s)" -lt "$end" ]; do
    states=""
    for s in "$@"; do
      states+="$s=$(svc_state "$s") "
    done
    mark "${states}| $(db_counts)"
    sleep 5
  done
}

# Recovered = every container healthy and no outbox row (order or payment) unsent for more than 10 s.
# A running container without a health check counts as healthy (Loki is distroless), the same rule as wait_healthy in
# scripts/vm/lib.sh.
wait_recovered() { # [timeout seconds, default 300]
  local timeout=${1:-300} deadline unhealthy counts o_oldest p_oldest
  deadline=$(( $(date +%s) + timeout ))
  while :; do
    unhealthy=$(compose ps --all --format '{{.Service}} {{.State}} {{.Health}}' 2>/dev/null \
      | awk '!($3 == "healthy" || ($3 == "" && $2 == "running")) {
          printf "%s%s(%s)", sep, $1, ($3 == "" ? $2 "/no-healthcheck" : $3); sep = " " }')
    counts=$(db_counts)
    mark "${unhealthy:-all healthy} | $counts"
    o_oldest=$(sed -n 's/.*order outbox unsent [0-9]* (oldest \([0-9]*\)s).*/\1/p' <<<"$counts")
    p_oldest=$(sed -n 's/.*payment outbox unsent [0-9]* (oldest \([0-9]*\)s).*/\1/p' <<<"$counts")
    if [ -z "$unhealthy" ] && [ -n "$o_oldest" ] && [ "$o_oldest" -le 10 ] \
        && [ -n "$p_oldest" ] && [ "$p_oldest" -le 10 ]; then
      mark "RECOVERED: all containers healthy, no outbox row older than 10 s"
      return 0
    fi
    if [ "$(date +%s)" -ge "$deadline" ]; then
      mark "NOT RECOVERED after $timeout s (keep this output)"
      return 1
    fi
    sleep 5
  done
}

# Orders created since the drill started, by status and failure reason (who got hurt, and how).
orders_since_start() {
  log "Orders created since the drill started"
  compose exec -T postgres psql -X -q -U postgres -d order_db -c "
    SELECT status, coalesce(failure_reason, '-') AS reason, count(*) AS orders
    FROM orders WHERE created_at >= to_timestamp($DRILL_T0)
    GROUP BY 1, 2 ORDER BY 1, 2" 2>/dev/null || echo "  (database not reachable)"
}

drill_end() {
  orders_since_start
  log "Drill finished after $(( $(date +%s) - DRILL_T0 )) s"
  echo "  next: let k6 finish, wait 1 minute, then:"
  echo "    STOCK=100000 ONE_ORDER_PER_USER=0 bash /opt/flashsale/src/scripts/vm/verify-invariants.sh"
}
