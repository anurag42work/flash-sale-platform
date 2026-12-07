#!/usr/bin/env bash
# Drill 1: Redis stopped during load (step 5.2, docs/failure-drills.md). Run on the VM as ubuntu, while k6 holds:
#
#   bash /opt/flashsale/src/scripts/drills/01-redis-stop.sh            (DOWN_S=60 by default)
#
# Redis serves the gateway's rate limiter and catalog's product cache. Both are built to fail open (decisions 008,
# 020): requests should keep passing, catalog reads go to Postgres again. Redis is started again after DOWN_S.
set -euo pipefail
# shellcheck source=scripts/drills/lib.sh
. "$(dirname "$0")/lib.sh"
DOWN_S=${DOWN_S:-60}

drill_begin "Drill 1: Redis stopped for $DOWN_S s"
restore() { compose start redis >/dev/null; }
arm_restore

compose stop redis >/dev/null
mark "redis stopped"
watch_for "$DOWN_S" redis catalog-service gateway-service
restore_now
mark "redis started"
wait_recovered
drill_end
