#!/usr/bin/env bash
# Drill 5: Postgres restarted during load (step 5.2, docs/failure-drills.md). Run on the VM as ubuntu, while k6
# holds:
#
#   bash /opt/flashsale/src/scripts/drills/05-postgres-restart.sh
#
# `docker compose restart postgres` (SIGTERM, Postgres shuts down fast, then starts). Every service loses its pooled
# connections at once. Expected: errors only while Postgres is down, as 503 SERVICE_BUSY (incident 008), not 500;
# Hikari opens new connections by itself; Kafka listeners retry a busy database instead of dead-lettering.
# There is nothing to undo (Postgres comes back by itself); the status loop just watches the recovery.
set -euo pipefail
# shellcheck source=scripts/drills/lib.sh
. "$(dirname "$0")/lib.sh"

drill_begin "Drill 5: Postgres restarted"
restore() { compose start postgres >/dev/null; } # only matters if the restart was interrupted
arm_restore

compose restart postgres >/dev/null
mark "postgres restart command returned"
watch_for 30 postgres order-service catalog-service payment-service auth-service
restore_now
wait_recovered
drill_end
