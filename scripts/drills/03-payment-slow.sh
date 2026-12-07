#!/usr/bin/env bash
# Drill 3: slow payment provider during load (step 5.2, docs/failure-drills.md). Run on the VM as ubuntu, while k6
# holds:
#
#   bash /opt/flashsale/src/scripts/drills/03-payment-slow.sh          (LATENCY_MS=5000, SLOW_S=120 by default)
#
# payment-service is recreated with PAYMENT_PROVIDER_LATENCY_MS=LATENCY_MS (shell value beats .env; .env is not
# edited), kept slow for SLOW_S, then recreated with the normal value. Recreating takes payment-service down for
# its start time: that part is not the drill (the consumer just catches up), the slow window is.
# Expected (incident 005, decision 006): the TimeLimiter (2 s) fails each call, the circuit breaker opens after
# >= 10 calls with >= 50 % failures, then calls fail fast with PROVIDER_UNAVAILABLE: orders FAILED, stock released.
set -euo pipefail
# shellcheck source=scripts/drills/lib.sh
. "$(dirname "$0")/lib.sh"
LATENCY_MS=${LATENCY_MS:-5000}
SLOW_S=${SLOW_S:-120}
[[ "$LATENCY_MS" =~ ^[0-9]+$ ]] || die "LATENCY_MS must be a number"

recreate_payment() { # [latency ms]: empty = the normal value from .env / compose default
  if [ -n "${1:-}" ]; then
    (export PAYMENT_PROVIDER_LATENCY_MS="$1"; compose up -d --no-deps --no-build payment-service >/dev/null)
  else
    (unset PAYMENT_PROVIDER_LATENCY_MS; compose up -d --no-deps --no-build payment-service >/dev/null)
  fi
}
latency_now() {
  # shellcheck disable=SC2016 # expanded inside the container on purpose
  compose exec -T payment-service sh -c 'echo "${PAYMENT_PROVIDER_LATENCY_MS:-?}"' 2>/dev/null || echo "?"
}

drill_begin "Drill 3: payment provider latency $LATENCY_MS ms for $SLOW_S s"
restore() { recreate_payment; }
arm_restore

recreate_payment "$LATENCY_MS"
mark "payment-service recreated, provider latency $(latency_now) ms; waiting until healthy"
for _ in $(seq 90); do
  [ "$(svc_state payment-service)" = "running/healthy" ] && break
  sleep 2
done
[ "$(svc_state payment-service)" = "running/healthy" ] || die "payment-service not healthy after 180 s (restored on exit)"
mark "payment-service healthy: slow window starts"
watch_for "$SLOW_S" payment-service
restore_now
mark "payment-service recreated with latency $(latency_now) ms"
wait_recovered
drill_end
