#!/usr/bin/env bash
# Where does an order's time go? Server-side latency per service and endpoint for one load-test window (incident 010,
# docs/incidents/010-hot-stock-key.md). Run on the VM as ubuntu (Prometheus keeps 7 days of data):
#
#   bash /opt/flashsale/src/scripts/vm/latency-evidence.sh 2026-12-27T07:38:00Z 2026-12-27T07:39:00Z
#
# Before this script is merged: copy it out of the branch (not into /opt/flashsale/src) and point ROOT at the checkout:
#   ROOT=/opt/flashsale/src bash /opt/flashsale/latency-evidence-test.sh <start> <end>
#
# Read-only, same way as pool-evidence.sh: `promtool query instant` inside the Prometheus container, evaluated at
# <end> over [<start>, <end>]. Only POST requests (orders, reserve, release, sign-up), per job and uri:
#   - requests by status : how many, and how many were 409 (sold out) or 5xx
#   - p50 / p95          : from the http_server_requests histograms (bucket bounds: the value is an estimate
#                          inside its bucket, not an exact measurement)
#   - max                : the slowest single request (Micrometer's decaying max, so max_over_time is exact enough)
# Reading it: gateway POST /api/orders ~ what k6 sees minus the network. order-service minus catalog reserve =
# time spent in order-service itself (idempotency, saving the order). Catalog reserve minus its DB time
# (pool-evidence.sh: acquire + held) = time spent queued or starved for CPU inside catalog.
set -euo pipefail

ROOT=${ROOT:-$(cd "$(dirname "$0")/../.." && pwd)}
ENV_FILE=${ENV_FILE:-/opt/flashsale/.env}
JOBS=${JOBS:-gateway-service|order-service|catalog-service|auth-service}

# shellcheck source=scripts/vm/lib.sh
. "$ROOT/scripts/vm/lib.sh"
compose() { compose_with "$ROOT" --env-file "$ENV_FILE" "$@"; }

[[ $# -eq 2 ]] || die "usage: $0 <start> <end>   (UTC, e.g. 2026-12-27T07:38:00Z 2026-12-27T07:39:00Z)"
start=$(date -u -d "$1" +%s) || die "start is not a date: $1"
end=$(date -u -d "$2" +%s) || die "end is not a date: $2"
(( end > start )) || die "end must be after start"
window="$((end - start))s"
sel="job=~\"$JOBS\",method=\"POST\",uri!~\"/actuator.*\""

# query <label> <PromQL>: prints the label, then one line per series ({job=..., uri=...} => value @[time])
query() {
  local out
  printf '  %s\n' "$1"
  out=$(compose exec -T prometheus promtool query instant --time="$end" http://localhost:9090 "$2")
  printf '%s\n' "${out:-(no data: metric missing in this window)}" | sed 's/^/      /'
}

printf 'Window %s .. %s (%s), jobs %s, POST only\n' "$(date -u -d "@$start" +%FT%TZ)" "$(date -u -d "@$end" +%FT%TZ)" \
  "$window" "$JOBS"

log "Requests"
query "count by status" \
  "round(sum by (job, uri, status) (increase(http_server_requests_seconds_count{$sel}[$window])))"

log "Latency (seconds)"
query "p50" "histogram_quantile(0.5, sum by (job, uri, le) (increase(http_server_requests_seconds_bucket{$sel}[$window])))"
query "p95" "histogram_quantile(0.95, sum by (job, uri, le) (increase(http_server_requests_seconds_bucket{$sel}[$window])))"
query "max" "max by (job, uri) (max_over_time(http_server_requests_seconds_max{$sel}[$window]))"

# The caller's view of the same calls (order-service -> catalog / payment). RestClient records http.client.requests;
# there is no histogram for it (only http.server.requests has one), so average and max only. A call that timed out
# has no HTTP status: its status tag is CLIENT_ERROR or IO_ERROR. Client time much longer than the server time of the
# same uri = the request waited before the server's timer started (client connection pool, network, accept queue, CPU).
csel="job=~\"$JOBS\",method=\"POST\""
log "Calls to other services, as the caller saw them (seconds)"
query "count by status" "round(sum by (job, uri, status) (increase(http_client_requests_seconds_count{$csel}[$window])))"
query "avg" "sum by (job, uri) (increase(http_client_requests_seconds_sum{$csel}[$window])) / sum by (job, uri) (increase(http_client_requests_seconds_count{$csel}[$window]))"
query "max" "max by (job, uri, status) (max_over_time(http_client_requests_seconds_max{$csel}[$window]))"

# A stop-the-world GC pause stops every thread of that JVM, the timers of requests in flight included: a pause
# in order-service lengthens its client calls although the other service was fast. The gc label names the
# collector: Copy / MarkSweepCompact = Serial GC (the JVM picks it when a container has < 2 CPUs or < 1792 MB),
# G1 Young / Old Generation = G1. No CPU here: Prometheus scrapes every 15 s, too coarse for a 5 s sale.
gsel="job=~\"$JOBS\""
log "JVM: garbage-collection pauses (seconds)"
query "longest pause, by collector and cause" \
  "max by (job, gc, cause) (max_over_time(jvm_gc_pause_seconds_max{$gsel}[$window])) > 0"
query "total paused in the window" "sum by (job) (increase(jvm_gc_pause_seconds_sum{$gsel}[$window]))"
query "pauses in the window" "round(sum by (job) (increase(jvm_gc_pause_seconds_count{$gsel}[$window])))"
query "old generation used after GC, max (bytes) vs max size" \
  "max by (job) (max_over_time(jvm_gc_live_data_size_bytes{$gsel}[$window])) / max by (job) (jvm_gc_max_data_size_bytes{$gsel})"

printf '\nCounts come from increase(): extrapolated to the window, and a series that first appears inside the window\n'
printf '(e.g. the first 503 since the container started) is undercounted, down to 0. Use k6 for exact counts.\n'
