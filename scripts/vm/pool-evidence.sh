#!/usr/bin/env bash
# Connection-pool evidence for one load-test window (incident 008, docs/incidents/008-pool-exhaustion.md).
# Run on the VM as ubuntu (Prometheus keeps 7 days of data):
#
#   bash /opt/flashsale/src/scripts/vm/pool-evidence.sh 2026-12-01T19:34:50Z 2026-12-01T19:38:52Z
#
# Before this script is merged (VM checkout without it): copy it to the home folder and point ROOT at the checkout
# (don't copy it into /opt/flashsale/src: an untracked file there can make the next deploy's checkout fail):
#   ROOT=/opt/flashsale/src bash ~/pool-evidence.sh <start> <end>
#
# Read-only. Each query runs `promtool query instant` inside the Prometheus container (no extra tool on the VM,
# Prometheus stays on its private port), evaluated at <end> over the window [<start>, <end>]. Output is metric
# values only: the script reads no secrets and prints none (.env is only used by docker compose itself).
#
# For order-service and catalog-service it prints:
#   - pending / active / pool size  : did threads queue for a connection, and was the whole pool in use?
#   - timeouts                      : borrows that gave up after connection-timeout (Hikari default 30 s)
#   - acquire max / avg             : how long a thread waited for a connection
#   - usage (held) max / avg        : how long a connection was HELD per borrow. Long = long transactions;
#                                     short while pending is high = the pool (or the CPU behind it) is the limit
#   - process CPU, live threads, request rate
# The *_max gauges are Micrometer's decaying maximum (about the last 2 minutes), so max_over_time gives the
# window's maximum. Averages are increase(sum) / increase(count) over the window.
set -euo pipefail

ROOT=${ROOT:-$(cd "$(dirname "$0")/../.." && pwd)}
ENV_FILE=${ENV_FILE:-/opt/flashsale/.env}
JOBS=${JOBS:-order-service|catalog-service}

# shellcheck source=scripts/vm/lib.sh
. "$ROOT/scripts/vm/lib.sh"
compose() { compose_with "$ROOT" --env-file "$ENV_FILE" "$@"; }

[[ $# -eq 2 ]] || die "usage: $0 <start> <end>   (UTC, e.g. 2026-12-01T19:34:50Z 2026-12-01T19:38:52Z)"
start=$(date -u -d "$1" +%s) || die "start is not a date: $1"
end=$(date -u -d "$2" +%s) || die "end is not a date: $2"
(( end > start )) || die "end must be after start"
window="$((end - start))s"
sel="job=~\"$JOBS\""

# query <label> <PromQL>: prints the label, then one line per job ({job="..."} => value @[time])
query() {
  local out
  printf '  %s\n' "$1"
  out=$(compose exec -T prometheus promtool query instant --time="$end" http://localhost:9090 "$2")
  printf '%s\n' "${out:-(no data: metric missing in this window)}" | sed 's/^/      /'
}

printf 'Window %s .. %s (%s), jobs %s\n' "$(date -u -d "@$start" +%FT%TZ)" "$(date -u -d "@$end" +%FT%TZ)" \
  "$window" "$JOBS"

log "Pool"
query "pool size (max connections)" "max by (job) (hikaricp_connections_max{$sel})"
query "active connections, max" "max by (job) (max_over_time(hikaricp_connections_active{$sel}[$window]))"
query "pending threads, max" "max by (job) (max_over_time(hikaricp_connections_pending{$sel}[$window]))"
query "timeouts (count)" "sum by (job) (increase(hikaricp_connections_timeout_total{$sel}[$window]))"

log "Wait for a connection (seconds)"
query "acquire, max" "max by (job) (max_over_time(hikaricp_connections_acquire_seconds_max{$sel}[$window]))"
query "acquire, avg" "sum by (job) (increase(hikaricp_connections_acquire_seconds_sum{$sel}[$window])) / sum by (job) (increase(hikaricp_connections_acquire_seconds_count{$sel}[$window]))"

log "Connection held per borrow (seconds): long = long transactions"
query "usage (held), max" "max by (job) (max_over_time(hikaricp_connections_usage_seconds_max{$sel}[$window]))"
query "usage (held), avg" "sum by (job) (increase(hikaricp_connections_usage_seconds_sum{$sel}[$window])) / sum by (job) (increase(hikaricp_connections_usage_seconds_count{$sel}[$window]))"
query "borrows per second" "sum by (job) (rate(hikaricp_connections_usage_seconds_count{$sel}[$window]))"

log "Process"
# Not system_cpu_usage: inside a container the JVM reports the container's CPU there, not the VM's (it showed the
# same value as process_cpu_usage). Busy CPU of the whole VM comes from vmstat (runbook 15).
query "process CPU, max (0..1 of the CPUs the container may use)" "max by (job) (max_over_time(process_cpu_usage{$sel}[$window]))"
query "live threads, max" "max by (job) (max_over_time(jvm_threads_live_threads{$sel}[$window]))"
query "HTTP requests per second" "sum by (job) (rate(http_server_requests_seconds_count{$sel}[$window]))"
