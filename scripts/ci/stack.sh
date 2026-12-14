#!/usr/bin/env bash
# The whole platform on a throwaway GitHub Actions runner (step 3.2, ci.yml job "stack"): the same
# deploy/compose.yml as the VM, local amd64 images, fresh volumes, throwaway secrets.
#
#   bash scripts/ci/stack.sh up            # secrets + keys, build the 5 images from the jars in */target (built
#                                          # before by ci.yml), start, wait until healthy
#   bash scripts/ci/stack.sh kafka-check   # every consumer group has partitions (fresh volume, auto-create off)
#   bash scripts/ci/stack.sh obs-check     # Prometheus targets up, real metric/label names, Grafana dashboards,
#                                          # one e2e order = one trace across 4 services in Zipkin, and its log
#                                          # lines in Loki (step C1)
#   bash scripts/ci/stack.sh logs          # on failure: status + last log lines of every container
#   bash scripts/ci/stack.sh down          # stop and delete everything, volumes included
#
# Works on Linux with Docker (CI). Not for the 8 GB laptop: it starts all 13 containers (~6.75 GiB of limits).
set -euo pipefail

ROOT=$(cd "$(dirname "$0")/../.." && pwd)
WORK=${STACK_DIR:-${RUNNER_TEMP:-/tmp}/flashsale-stack}
ENV_FILE=$WORK/.env
KEYS_DIR=$WORK/keys

SERVICES=(auth-service catalog-service order-service payment-service gateway-service)
GROUPS_EXPECTED=(catalog-service order-service payment-service)

# shellcheck source=scripts/vm/lib.sh
. "$ROOT/scripts/vm/lib.sh"
compose() { compose_with "$ROOT" --env-file "$ENV_FILE" "$@"; }

up() {
  log "Throwaway secrets in $WORK (this runner only)"
  mkdir -p "$KEYS_DIR"
  chmod 700 "$WORK" "$KEYS_DIR"
  install -m 600 /dev/null "$ENV_FILE"
  for name in POSTGRES_PASSWORD AUTH_DB_PASSWORD CATALOG_DB_PASSWORD ORDER_DB_PASSWORD PAYMENT_DB_PASSWORD \
      GRAFANA_ADMIN_PASSWORD; do
    echo "$name=$(openssl rand -hex 24)" >> "$ENV_FILE"
  done
  { echo "APP_UID=$(id -u)"; echo "APP_GID=$(id -g)"; echo "KEYS_DIR=$KEYS_DIR"; } >> "$ENV_FILE"
  openssl genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:2048 -out "$KEYS_DIR/jwt-private.pem" 2>/dev/null
  openssl pkey -in "$KEYS_DIR/jwt-private.pem" -pubout -out "$KEYS_DIR/jwt-public.pem"
  chmod 600 "$KEYS_DIR/jwt-private.pem"
  compose config --quiet

  build_images

  local start
  log "Starting all containers: 8 of the app + Prometheus + Grafana + Zipkin + Loki + Alloy (fresh volumes)"
  start=$(date +%s)
  compose up -d
  wait_healthy 600
  echo "  healthy $(( $(date +%s) - start )) s after 'up'"
  compose ps --format 'table {{.Name}}\t{{.Status}}'
  # shellcheck disable=SC2046 # one argument per container id
  docker stats --no-stream --format 'table {{.Name}}\t{{.MemUsage}}\t{{.CPUPerc}}' $(compose ps -q)
}

# The 5 images, built from jars that are already on the runner (ci.yml builds them with ./mvnw and setup-java's
# Maven cache, like the test job), the same way Deploy builds them: JAR_FROM=jar-prebuilt + a "jars" build context
# (decision 011 section 10). No Maven inside Docker, so no Maven Central download there: the old `compose build`
# failed 3 times on it (PRs #45, #50, #51). Image name and PORT come from the compose file, so nothing is repeated
# here; compose then finds the images and doesn't build. A failed build prints its whole output.
build_images() {
  local jars=$WORK/jars config service jar file image port start
  config=$(compose config --format json)
  mkdir -p "$jars"
  for service in "${SERVICES[@]}"; do
    jar=""
    for file in "$ROOT/$service/target/$service"-*.jar; do   # *.jar does not match *.jar.original
      [ -f "$file" ] && jar=$file
    done
    [ -n "$jar" ] || die "no jar in $service/target: build the jars first (./mvnw -DskipTests package, as ci.yml does)"
    mkdir -p "$jars/$service/target"
    cp "$jar" "$jars/$service/target/"
    image=$(jq -r --arg s "$service" '.services[$s].image' <<<"$config")
    port=$(jq -r --arg s "$service" '.services[$s].build.args.PORT' <<<"$config")
    log "Building $image from $(basename "$jar") (prebuilt jar, no Maven)"
    start=$(date +%s)
    if ! docker build --progress=plain -f "$ROOT/deploy/Dockerfile" --build-arg SERVICE="$service" \
        --build-arg PORT="$port" --build-arg JAR_FROM=jar-prebuilt --build-context jars="$jars" -t "$image" "$ROOT" \
        > "$WORK/build-$service.log" 2>&1; then
      cat "$WORK/build-$service.log"
      die "image build failed: $service (full output above)"
    fi
    echo "  built in $(( $(date +%s) - start )) s"
  done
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

# Observability (step 4.1), after e2e so there is real traffic to see. Needs curl + jq (on the GitHub runner).
# Checks what the laptop can't: the REAL metric and label names. An alert rule or panel with a wrong name returns
# nothing, which looks exactly like "all fine".
obs_check() {
  # Published on the runner's loopback by compose.obs.yml. Overridable to test this function from another container.
  local prom=${PROM_URL:-http://127.0.0.1:9090} grafana=${GRAFANA_URL:-http://127.0.0.1:3000/grafana}
  local zipkin=${ZIPKIN_URL:-http://127.0.0.1:9411} loki=${LOKI_URL:-http://127.0.0.1:3100}
  local grafana_auth
  grafana_auth="admin:$(grep '^GRAFANA_ADMIN_PASSWORD=' "$ENV_FILE" | cut -d= -f2-)"
  query() { curl -fsS --get --data-urlencode "query=$1" "$prom/api/v1/query"; }
  series() { query "$1" | jq '.data.result | length'; }

  log "Prometheus: every target up (scraped every 15 s)"
  local deadline=$(( $(date +%s) + 90 )) down
  while :; do
    down=$(curl -fsS "$prom/api/v1/targets" | jq -r '.data.activeTargets[] | select(.health != "up") | .labels.job')
    [ -z "$down" ] && break
    [ "$(date +%s)" -lt "$deadline" ] || die "targets not up after 90 s: $down"
    sleep 5
  done
  curl -fsS "$prom/api/v1/targets" | jq -r '.data.activeTargets[] | "  \(.labels.job): \(.health)"'

  log "Prometheus: the e2e order is visible (orders_placed_total >= 1)"
  deadline=$(( $(date +%s) + 60 ))
  until [ "$(series 'orders_placed_total >= 1')" -ge 1 ]; do
    [ "$(date +%s)" -lt "$deadline" ] || die "orders_placed_total still < 1 after 60 s"
    sleep 5
  done
  echo "  ok"

  log "Prometheus: the series the alert rules and dashboards rely on exist, with these label names"
  local missing=0 check name expr
  local checks=(
    "HighErrorRate/p95: requests by status + uri|http_server_requests_seconds_count{job=\"order-service\", uri=\"/api/orders\", status=~\"2..\"}"
    "HighLatencyP95: histogram buckets (le)|http_server_requests_seconds_bucket{job=\"order-service\", uri=\"/api/orders\", le=\"+Inf\"}"
    "KafkaConsumerLagHigh: catalog lag|kafka_consumer_fetch_manager_records_lag_max{job=\"catalog-service\"}"
    "KafkaConsumerLagHigh: order lag|kafka_consumer_fetch_manager_records_lag_max{job=\"order-service\"}"
    "KafkaConsumerLagHigh: payment lag|kafka_consumer_fetch_manager_records_lag_max{job=\"payment-service\"}"
    "CircuitBreakerOpen: breaker state (name, state)|resilience4j_circuitbreaker_state{job=\"payment-service\", name=\"paymentProvider\", state=\"open\"}"
    "business: stock reserved|stock_reserve_total{result=\"reserved\"} >= 1"
    "business: outbox gauge order|outbox_pending{job=\"order-service\"}"
    "business: outbox gauge payment|outbox_pending{job=\"payment-service\"}"
    "business: idempotency counter|idempotency_replays_total"
    "pool: Hikari per DB service|count(hikaricp_connections_active) >= 4"
  )
  # Each target is scraped at its own moment within the 15 s cycle: orders_placed_total (order-service) can already
  # be visible while catalog-service hasn't been scraped since the reserve. So every check gets 30 s (2 scrapes).
  local metric found tries
  for check in "${checks[@]}"; do
    name=${check%%|*}
    expr=${check#*|}
    found=0
    for tries in 1 2 3 4 5 6 7; do
      if [ "$(series "$expr" 2>/dev/null || echo 0)" -ge 1 ]; then found=1; break; fi
      [ "$tries" -lt 7 ] && sleep 5
    done
    if [ "$found" -eq 1 ]; then
      echo "  OK       $name"
    else
      echo "  MISSING  $name: $expr"
      # What exists under that metric name: tells a renamed label (series listed) from a missing metric (none).
      metric=$(grep -oE '[a-z_:][a-z0-9_:]*' <<<"${expr#count(}" | head -n 1)
      echo "           series named $metric right now:"
      query "{__name__=\"$metric\"}" | jq -r '.data.result[] | "             \(.metric) = \(.value[1])"' | head -n 10
      [ "$(series "{__name__=\"$metric\"}")" -ge 1 ] || echo "             (none)"
      missing=$((missing + 1))
    fi
  done
  [ "$missing" -eq 0 ] || die "$missing expected series missing (metric or label renamed?)"

  log "Prometheus: 5 alert rules loaded, none firing on a healthy stack"
  curl -fsS "$prom/api/v1/rules" | jq -e '[.data.groups[].rules[] | select(.type == "alerting")] | length == 5' >/dev/null \
    || die "expected 5 alerting rules"
  local firing
  firing=$(curl -fsS "$prom/api/v1/alerts" | jq -r '.data.alerts[] | select(.state == "firing") | .labels.alertname')
  [ -z "$firing" ] || die "alerts firing on a healthy stack: $firing"
  echo "  ok"

  log "Grafana: health, datasources (Prometheus, Zipkin, Loki), 5 dashboards"
  curl -fsS "$grafana/api/health" | jq -e '.database == "ok"' >/dev/null || die "Grafana /api/health not ok"
  curl -fsS -u "$grafana_auth" "$grafana/api/datasources/uid/prometheus/health" | jq -e '.status == "OK"' >/dev/null \
    || die "Grafana cannot query Prometheus"
  curl -fsS -u "$grafana_auth" "$grafana/api/datasources/uid/zipkin/health" | jq -e '.status == "OK"' >/dev/null \
    || die "Grafana cannot query Zipkin"
  curl -fsS -u "$grafana_auth" "$grafana/api/datasources/uid/loki/health" | jq -e '.status == "OK"' >/dev/null \
    || die "Grafana cannot query Loki"
  curl -fsS -u "$grafana_auth" "$grafana/api/search?type=dash-db" | jq -e 'length == 5' >/dev/null \
    || die "expected 5 provisioned dashboards"
  echo "  ok"

  log "Grafana dashboards: every panel query runs (errors fail; 'no data' is listed, e.g. no failed order yet)"
  local file errors=0 nodata=0 result
  while IFS=$'\t' read -r file expr; do
    result=$(curl -sS --get --data-urlencode "query=$expr" "$prom/api/v1/query")
    if [ "$(jq -r .status <<<"$result")" != success ]; then
      echo "  ERROR    $file: $expr -> $(jq -r .error <<<"$result")"
      errors=$((errors + 1))
    elif [ "$(jq '.data.result | length' <<<"$result")" -eq 0 ]; then
      echo "  no data  $file: $expr"
      nodata=$((nodata + 1))
    fi
  done < <(jq -r '.panels[] | select(.datasource.type == "prometheus") | .targets[] | [input_filename,
             (.expr | gsub("[$]__rate_interval"; "1m") | gsub("[$]__range"; "1h") | gsub("[$]job"; ".*"))] | @tsv' \
             "$ROOT"/deploy/grafana/dashboards/*.json | sed "s|$ROOT/deploy/grafana/dashboards/||")
  # Loki panels (step C1): LogQL against Loki. A log query ({...}) runs as a range query, a metric query (rate,
  # count_over_time) as an instant query. Errors fail; "no data" is fine (no ERROR line yet on a healthy stack).
  local endpoint
  while IFS=$'\t' read -r file expr; do
    endpoint=query
    [[ "$expr" == "{"* ]] && endpoint=query_range
    result=$(curl -sS --get --data-urlencode "query=$expr" "$loki/loki/api/v1/$endpoint")
    if [ "$(jq -r .status <<<"$result" 2>/dev/null)" != success ]; then
      echo "  ERROR    $file (Loki): $expr -> $result"
      errors=$((errors + 1))
    fi
  done < <(jq -r '.panels[] | select(.datasource.type == "loki") | .targets[] | [input_filename,
             (.expr | gsub("[$]job"; ".+"))] | @tsv' "$ROOT"/deploy/grafana/dashboards/*.json \
             | sed "s|$ROOT/deploy/grafana/dashboards/||")
  [ "$errors" -eq 0 ] || die "$errors dashboard queries fail"
  echo "  all queries run ($nodata Prometheus queries without data right now)"

  # Step 4.2: the e2e order must be ONE trace from the gateway to payment. A break anywhere (outbox, Kafka headers,
  # the bulkhead thread) splits it into several traces, each with fewer services. Spans arrive asynchronously
  # (reporter batches ~1 s, the outbox relay polls every 500 ms), hence the retry.
  log "Zipkin: one e2e order is one trace across gateway, order, catalog and payment"
  local want='["catalog-service","gateway-service","order-service","payment-service"]' best=""
  deadline=$(( $(date +%s) + 60 ))
  while :; do
    # Per trace that touches payment-service: the sorted set of services in it. Keep the trace with the most.
    best=$(curl -fsS "$zipkin/api/v2/traces?serviceName=payment-service&limit=50&lookback=3600000" | jq -c '
      map({id: .[0].traceId, spans: length, services: (map(.localEndpoint.serviceName) | unique)})
      | max_by(.services | length) // empty')
    if [ -n "$best" ] && jq -e --argjson want "$want" '(.services - (.services - $want)) == $want' <<<"$best" >/dev/null
    then break; fi
    [ "$(date +%s)" -lt "$deadline" ] || die "no trace with all 4 services after 60 s; best: ${best:-none}"
    sleep 5
  done
  echo "  $(jq -r '"trace \(.id): \(.spans) spans from \(.services | join(", "))"' <<<"$best")"

  # Step C1: the same order's log lines reached Loki through Alloy, findable by the trace id they carry (a JSON
  # field, not a label). Alloy discovers new containers every 10 s and Loki makes lines queryable within seconds.
  log "Loki: the e2e order's log lines, found by its trace id"
  local trace_id lines
  trace_id=$(jq -r .id <<<"$best")
  deadline=$(( $(date +%s) + 60 ))
  while :; do
    lines=$(curl -fsS --get --data-urlencode "query={service=~\".+-service\"} |= \"$trace_id\"" \
      --data-urlencode "since=1h" --data-urlencode "limit=200" "$loki/loki/api/v1/query_range" \
      | jq -c '[.data.result[] | {service: .stream.service, n: (.values | length)}]
               | group_by(.service) | map({service: .[0].service, lines: (map(.n) | add)})')
    [ "$(jq 'length' <<<"$lines")" -ge 1 ] && break
    [ "$(date +%s)" -lt "$deadline" ] || die "no log line with trace id $trace_id in Loki after 60 s"
    sleep 5
  done
  echo "  $(jq -r 'map("\(.service): \(.lines)") | join(", ")' <<<"$lines") line(s) with trace $trace_id"

  # Cardinality guard: only these index labels. A label per traceId/userId/order would create a stream per request.
  log "Loki: index labels are only service, container, level"
  local labels
  labels=$(curl -fsS "$loki/loki/api/v1/labels" | jq -c '.data - ["container", "level", "service"]')
  [ "$labels" = "[]" ] || die "unexpected Loki labels (cardinality): $labels"
  echo "  ok"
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
  obs-check) obs_check ;;
  logs) logs ;;
  down) down ;;
  *) die "usage: $0 up | kafka-check | obs-check | logs | down" ;;
esac
