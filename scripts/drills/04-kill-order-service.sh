#!/usr/bin/env bash
# Drill 4: order-service crashes during load (step 5.2, docs/failure-drills.md). Run on the VM as ubuntu, while k6
# holds:
#
#   bash /opt/flashsale/src/scripts/drills/04-kill-order-service.sh    (DOWN_S=20 by default)
#
# docker kill = SIGKILL: no graceful shutdown, in-flight requests die mid-way (like a JVM crash or a host failure).
# Docker's restart policy does not restart a container stopped with docker kill, so the script starts it again
# after DOWN_S.
# Look for (verify-invariants.sh afterwards): orders lost or duplicated, stock reserved without an order (the crash
# form of incident 015), idempotency keys left IN_PROGRESS (expected after a crash; since incident 019 a retry takes
# them over after 1 minute), outbox rows committed before the crash but published only after the restart.
set -euo pipefail
# shellcheck source=scripts/drills/lib.sh
. "$(dirname "$0")/lib.sh"
DOWN_S=${DOWN_S:-20}

drill_begin "Drill 4: order-service killed, down for $DOWN_S s"
restore() { compose start order-service >/dev/null; }
arm_restore

id=$(compose ps -q order-service)
[ -n "$id" ] || die "order-service is not running"
docker kill "$id" >/dev/null
mark "order-service killed (SIGKILL)"
watch_for "$DOWN_S" order-service
restore_now
mark "order-service started"
wait_recovered
drill_end
