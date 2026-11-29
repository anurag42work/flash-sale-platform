#!/usr/bin/env bash
# The whole platform on a throwaway GitHub Actions runner (step 3.2, ci.yml job "stack"): the same
# deploy/compose.yml as the VM, local amd64 images, fresh volumes, throwaway secrets.
#
#   bash scripts/ci/stack.sh up            # secrets + keys, build the 5 images, start, wait until healthy
#   bash scripts/ci/stack.sh kafka-check   # every consumer group has partitions (fresh volume, auto-create off)
#   bash scripts/ci/stack.sh logs          # on failure: status + last log lines of every container
#   bash scripts/ci/stack.sh down          # stop and delete everything, volumes included
#
# Works on Linux with Docker (CI). Not for the 8 GB laptop: it starts all 8 containers (~5 GB of limits).
set -euo pipefail

ROOT=$(cd "$(dirname "$0")/../.." && pwd)
WORK=${STACK_DIR:-${RUNNER_TEMP:-/tmp}/flashsale-stack}
ENV_FILE=$WORK/.env
KEYS_DIR=$WORK/keys
COMPOSE_FILE=$ROOT/deploy/compose.yml
SERVICES=(auth-service catalog-service order-service payment-service gateway-service)
GROUPS_EXPECTED=(catalog-service order-service payment-service)

# shellcheck source=scripts/vm/lib.sh
. "$ROOT/scripts/vm/lib.sh"
compose() { docker compose -f "$COMPOSE_FILE" --env-file "$ENV_FILE" "$@"; }

up() {
  log "Throwaway secrets in $WORK (this runner only)"
  mkdir -p "$KEYS_DIR"
  chmod 700 "$WORK" "$KEYS_DIR"
  install -m 600 /dev/null "$ENV_FILE"
  for name in POSTGRES_PASSWORD AUTH_DB_PASSWORD CATALOG_DB_PASSWORD ORDER_DB_PASSWORD PAYMENT_DB_PASSWORD; do
    echo "$name=$(openssl rand -hex 24)" >> "$ENV_FILE"
  done
  { echo "APP_UID=$(id -u)"; echo "APP_GID=$(id -g)"; echo "KEYS_DIR=$KEYS_DIR"; } >> "$ENV_FILE"
  openssl genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:2048 -out "$KEYS_DIR/jwt-private.pem" 2>/dev/null
  openssl pkey -in "$KEYS_DIR/jwt-private.pem" -pubout -out "$KEYS_DIR/jwt-public.pem"
  chmod 600 "$KEYS_DIR/jwt-private.pem"
  compose config --quiet

  # One after the other: the builds share one Maven cache mount, and parallel writes to one ~/.m2 aren't safe.
  local service start
  for service in "${SERVICES[@]}"; do
    log "Building $service"
    start=$(date +%s)
    compose build --quiet "$service"
    echo "  $service built in $(( $(date +%s) - start )) s"
  done

  log "Starting all 8 containers (fresh volumes)"
  start=$(date +%s)
  compose up -d
  wait_healthy 300
  echo "  healthy $(( $(date +%s) - start )) s after 'up'"
  compose ps --format 'table {{.Name}}\t{{.Status}}'
  # shellcheck disable=SC2046 # one argument per container id
  docker stats --no-stream --format 'table {{.Name}}\t{{.MemUsage}}\t{{.CPUPerc}}' $(compose ps -q)
}

# With KAFKA_AUTO_CREATE_TOPICS_ENABLE=false a consumer whose topic doesn't exist yet gets no partitions until the
# producing service has created it. After e2e every group must have its partitions assigned.
kafka_check() {
  log "Kafka consumer groups (fresh volume, topic auto-create off)"
  local group out missing=""
  for group in "${GROUPS_EXPECTED[@]}"; do
    out=$(compose exec -T -e KAFKA_HEAP_OPTS=-Xmx64m kafka /opt/kafka/bin/kafka-consumer-groups.sh \
      --bootstrap-server localhost:9092 --describe --group "$group" 2>/dev/null || true)
    echo "$out"
    # Assigned partition lines have a consumer id in column 7 ("-" = no consumer).
    if ! echo "$out" | awk -v g="$group" '$1 == g && $7 != "-" { found = 1 } END { exit !found }'; then
      missing="$missing $group"
    fi
  done
  [ -z "$missing" ] || die "consumer group(s) without partitions:$missing"
  echo "  every consumer group has its partitions"
}

logs() {
  compose ps --all || true
  local service
  for service in $(compose config --services); do
    log "$service (last 60 lines)"
    compose logs --no-log-prefix --tail=60 "$service" || true
  done
}

down() { compose down -v --remove-orphans || true; rm -rf "$WORK"; }

case "${1:-}" in
  up) up ;;
  kafka-check) kafka_check ;;
  logs) logs ;;
  down) down ;;
  *) die "usage: $0 up | kafka-check | logs | down" ;;
esac
