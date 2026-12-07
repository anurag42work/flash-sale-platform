#!/usr/bin/env bash
# Drill 2: Kafka stopped during load (step 5.2, docs/failure-drills.md). Run on the VM as ubuntu, while k6 holds:
#
#   bash /opt/flashsale/src/scripts/drills/02-kafka-stop.sh            (DOWN_S=120 by default)
#
# Orders are saved with an outbox row in the same transaction (incident 003), so order creation should not need
# Kafka: expect 202s to continue, unsent outbox rows to pile up, then drain after Kafka is back; payments and order
# decisions arrive late. Watch "order outbox unsent (oldest Ns)" grow, then fall.
set -euo pipefail
# shellcheck source=scripts/drills/lib.sh
. "$(dirname "$0")/lib.sh"
DOWN_S=${DOWN_S:-120}

drill_begin "Drill 2: Kafka stopped for $DOWN_S s"
restore() { compose start kafka >/dev/null; }
arm_restore

compose stop kafka >/dev/null
mark "kafka stopped"
watch_for "$DOWN_S" kafka order-service payment-service
restore_now
mark "kafka started"
wait_recovered 600
drill_end
