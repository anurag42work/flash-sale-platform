#!/usr/bin/env bash
# How many catalog transactions wait for a row lock during a flash sale (C2, incident 010: one hot stock row).
# Run on the VM as ubuntu, started when k6 starts (the sale begins later, after the sign-up phase):
#
#   DURATION=240 bash /opt/flashsale/src/scripts/vm/lock-evidence.sh
#
# Read-only. One psql process in the postgres container looks at pg_stat_activity of catalog_db every 0.2 s for
# DURATION seconds (default 60): sessions running a statement, sessions waiting for a lock (tuple = another buyer's
# UPDATE of the same row, transactionid = waiting for that buyer's transaction to end), and how long the longest
# waiter has waited so far. A sample is a snapshot: a wait shorter than 0.2 s is often missed, so the counts are a
# lower bound. Then it prints a summary and the 10 samples with the most lock waits.
set -euo pipefail

ROOT=${ROOT:-$(cd "$(dirname "$0")/../.." && pwd)}
ENV_FILE=${ENV_FILE:-/opt/flashsale/.env}
DURATION=${DURATION:-60}

# shellcheck source=scripts/vm/lib.sh
. "$ROOT/scripts/vm/lib.sh"
compose() { compose_with "$ROOT" --env-file "$ENV_FILE" "$@"; }

[[ "$DURATION" =~ ^[1-9][0-9]{0,3}$ ]] || die "DURATION must be a number of seconds from 1 to 9999"
samples=$((DURATION * 5))

log "Sampling catalog_db every 0.2 s for $DURATION s (from $(date -u +%T) UTC)"
# Fields: time | active | lock waits | of them tuple | of them transactionid | longest lock wait so far (ms)
compose exec -T postgres psql -qAt -F '|' -U postgres -d postgres <<SQL |
SELECT to_char(clock_timestamp() AT TIME ZONE 'UTC', 'HH24:MI:SS.MS'),
       count(*) FILTER (WHERE state = 'active'),
       count(*) FILTER (WHERE wait_event_type = 'Lock'),
       count(*) FILTER (WHERE wait_event_type = 'Lock' AND wait_event = 'tuple'),
       count(*) FILTER (WHERE wait_event_type = 'Lock' AND wait_event = 'transactionid'),
       coalesce(round(1000 * extract(epoch FROM
           max(clock_timestamp() - state_change) FILTER (WHERE wait_event_type = 'Lock'))), 0)
  FROM pg_stat_activity
 WHERE datname = 'catalog_db' AND backend_type = 'client backend' AND pid <> pg_backend_pid()
\watch i=0.2 c=$samples
SQL
  awk -F'|' '
    NF == 6 {
      n++; line[n] = $0; waits[n] = $3
      if ($2 > maxActive) maxActive = $2
      if ($3 > 0) { withWaits++; if (!first) first = $1; last = $1 }
      if ($3 > maxWaits) { maxWaits = $3; maxAt = $1 }
      if ($6 > maxWait) maxWait = $6
      tuple += $4; xid += $5
    }
    END {
      if (n == 0) { print "  no samples (is postgres running?)"; exit 1 }
      printf "  samples                       %d\n", n
      printf "  samples with a lock wait      %d (%.0f %%)%s\n", withWaits, 100 * withWaits / n,
        withWaits ? ", first " first ", last " last : ""
      printf "  most sessions running at once %d\n", maxActive
      printf "  most lock waits at once       %d%s\n", maxWaits, maxWaits ? " at " maxAt : ""
      printf "  longest lock wait seen        %d ms\n", maxWait
      printf "  lock waits by type            tuple %d, transactionid %d (summed over the samples)\n", tuple, xid
      if (withWaits) {
        print ""
        print "  The 10 samples with the most lock waits (time | active | waits | tuple | transactionid | longest ms):"
        for (k = 1; k <= 10; k++) {
          best = 0
          for (i = 1; i <= n; i++) if (!used[i] && waits[i] > 0 && (!best || waits[i] > waits[best])) best = i
          if (!best) break
          used[best] = 1; print "    " line[best]
        }
      }
    }'
