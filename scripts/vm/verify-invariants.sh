#!/usr/bin/env bash
# Invariant check after a flash-sale or volume run (step 5.1, docs/deploy/oracle-vm.md section 16). Run on the VM as
# ubuntu, BEFORE the run (to note the DLT counts) and >= 1 minute AFTER it (when the queues are drained):
#
#   STOCK=100 bash /opt/flashsale/src/scripts/vm/verify-invariants.sh            (newest FLASH- product)
#   STOCK=100 SKU=FLASH-20261204-101500 bash /opt/flashsale/src/scripts/vm/verify-invariants.sh
#   STOCK=100000 ONE_ORDER_PER_USER=0 bash ...                  (failure drills: users buy many times, step 5.2)
#
# Read-only. Part 1: scripts/verify-invariants.sql in the postgres container (stock, duplicates, stuck keys, outbox).
# Part 2: Kafka in the kafka container: consumer lag of every group (expect 0 when quiet) and the message count of
# every .DLT topic. DLT counts only grow (messages are kept 7 days): compare the AFTER numbers with the BEFORE numbers.
# Exit code 1 if any check FAILs, so it can be used in a script.
set -euo pipefail

ROOT=${ROOT:-$(cd "$(dirname "$0")/../.." && pwd)}
ENV_FILE=${ENV_FILE:-/opt/flashsale/.env}
STOCK=${STOCK:-100}
SKU=${SKU:-}
ONE_ORDER_PER_USER=${ONE_ORDER_PER_USER:-1}
BOOTSTRAP=localhost:9092
BIN=/opt/kafka/bin

# shellcheck source=scripts/vm/lib.sh
. "$ROOT/scripts/vm/lib.sh"
compose() { compose_with "$ROOT" --env-file "$ENV_FILE" "$@"; }
# Kafka CLI tools inside the broker container, with a small heap (the broker's own limit is tight).
kafka() { compose exec -T -e KAFKA_HEAP_OPTS=-Xmx128m kafka "$@"; }

[[ "$STOCK" =~ ^[0-9]+$ ]] || die "STOCK must be a number"
[[ -z "$SKU" || "$SKU" =~ ^FLASH-[0-9-]+$ ]] || die "SKU must look like FLASH-20261204-101500"
[[ "$ONE_ORDER_PER_USER" =~ ^[01]$ ]] || die "ONE_ORDER_PER_USER must be 1 (flash sale) or 0 (drills)"

failed=0

log "Databases (scripts/verify-invariants.sql)"
if ! sql_out=$(compose exec -T postgres psql -X -q -U postgres -d catalog_db -v stock="$STOCK" -v sku="$SKU" -v one_order="$ONE_ORDER_PER_USER" \
    < "$ROOT/scripts/verify-invariants.sql" 2>&1); then
  printf '%s\n' "$sql_out"
  die "SQL check stopped (\"no rows returned for \\gset\" = no FLASH- product: run flash-sale-seed.sh first)"
fi
printf '%s\n' "$sql_out"
if printf '%s\n' "$sql_out" | grep -q '| FAIL'; then
  failed=1
fi

log "Kafka: consumer lag (expect 0 when the system is quiet)"
# Columns of --describe: GROUP TOPIC PARTITION CURRENT-OFFSET LOG-END-OFFSET LAG ... ; LAG is "-" before a group's
# first commit on a partition (counted as 0).
lag=$(kafka "$BIN/kafka-consumer-groups.sh" --bootstrap-server "$BOOTSTRAP" --describe --all-groups 2>/dev/null \
  | awk '$6 ~ /^[0-9]+$/ { lag[$1] += $6; total += $6 } END {
      for (g in lag) printf "  %-40s lag %d\n", g, lag[g]; printf "TOTAL %d\n", total + 0 }')
printf '%s\n' "$lag" | grep -v '^TOTAL'
total_lag=$(printf '%s\n' "$lag" | awk '/^TOTAL/ { print $2 }')
if [ "${total_lag:-0}" -eq 0 ]; then
  echo "  total lag 0: PASS"
else
  echo "  total lag $total_lag: FAIL (wait a minute and run again; still > 0 = a consumer is stuck)"
  failed=1
fi

log "Kafka: dead-letter topics (compare with the count BEFORE the run)"
for t in $(kafka "$BIN/kafka-topics.sh" --bootstrap-server "$BOOTSTRAP" --list | grep '\.DLT$' || true); do
  count=$(kafka "$BIN/kafka-get-offsets.sh" --bootstrap-server "$BOOTSTRAP" --topic "$t" \
    | awk -F: '{ sum += $3 } END { print sum + 0 }')
  printf '  %-40s messages %s\n' "$t" "$count"
done

if [ "$failed" -eq 0 ]; then
  log "All checks PASSED (DLT counts: compare by hand)"
else
  log "Some checks FAILED (see above)"
  exit 1
fi
