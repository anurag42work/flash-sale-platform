#!/usr/bin/env bash
# Warms up freshly started services (C2b). deploy.sh runs it at the end of every deploy (~4 minutes). By hand, on the
# VM as ubuntu, when all containers are healthy:
#
#   bash /opt/flashsale/src/scripts/vm/warm-up.sh
#
# Why: "healthy" only means the service can answer. A new JVM is still slow (code not compiled yet, first use of
# connections and caches), and a 200-user flash sale right after a deploy had 132 unexpected answers; the same code
# had 0 once warm (docs/performance.md, flash sale, 2026-12-20).
#
# Sends ROUNDS rounds of requests, at most PARALLEL at once, and prints the latency of every round: when the numbers
# stop falling, the services are warm. One round:
#   40  orders through the gateway for WARMUP-STOCK  -> 202: token check, order, outbox, Kafka, payment. Real orders.
#   260 orders straight to order-service for WARMUP-EMPTY (0 units) -> 409: order -> catalog -> stock row. Saves no
#       order. Past the gateway, because it allows 2 orders/s per user. Marked "not sampled", so they do not push
#       useful traces out of Zipkin (it keeps 50 000 spans, and production traces every request).
#   100 product reads through the gateway -> 200.
# Leaves behind per run: 20 users (warmup-...@example.com) and 40 x ROUNDS orders.
# 40 rounds because that was measured: 200-user flash sale after a restart had 37 unexpected answers with 10 rounds
# and 0 with 40 (docs/performance.md).
#
# Fails when the last round still has unexpected answers. Earlier rounds may have some: that is the cold start.
set -euo pipefail

# ROOT can be set to try a version of this script that is not deployed yet (copied to another folder).
ROOT=${ROOT:-$(cd "$(dirname "$0")/../.." && pwd)}
ENV_FILE=${ENV_FILE:-/opt/flashsale/.env}
GATEWAY=${GATEWAY:-http://127.0.0.1:8080}
ROUNDS=${ROUNDS:-40}
PARALLEL=${PARALLEL:-10}
USERS=20

# shellcheck source=scripts/vm/lib.sh
. "$ROOT/scripts/vm/lib.sh"
compose() { compose_with "$ROOT" --env-file "$ENV_FILE" "$@"; }

[[ "$ROUNDS" =~ ^[1-9][0-9]?$ ]] || die "ROUNDS must be a number from 1 to 99"
[[ "$PARALLEL" =~ ^[1-9][0-9]?$ ]] || die "PARALLEL must be a number from 1 to 99"

WORK=$(mktemp -d) # only this user can read it (it holds the tokens of the warm-up users)
trap 'rm -rf "$WORK"' EXIT
REQUESTS=$WORK/requests
RESULTS=$WORK/results

uuid() { # sets UUID. No $( ): starting a process per request would cost CPU the services need.
  read -r UUID < /proc/sys/kernel/random/uuid
}

# Adds one request to the curl config file. One curl process then sends them all and keeps its connections open.
add() { # <label> <url> <response file> <JSON body, '' = GET> <header>...
  local label=$1 url=$2 out=$3 body=$4 header
  shift 4
  if [ -s "$REQUESTS" ]; then echo "next"; fi
  echo "url = \"$url\""
  echo "output = \"$out\""
  echo "max-time = 20"
  echo "write-out = \"$label %{http_code} %{time_total}\\n\""
  if [ -n "$body" ]; then
    echo "header = \"Content-Type: application/json\""
    echo "data = \"${body//\"/\\\"}\""
  fi
  for header in "$@"; do echo "header = \"$header\""; done
} >> "$REQUESTS"

# Sends everything in the config file. Result lines: <label> <HTTP status> <seconds>; status 000 = no answer.
send() { # <max parallel>
  curl -s --parallel --parallel-max "$1" --config "$REQUESTS" > "$RESULTS" || true
  : > "$REQUESTS"
}

count_status() { # <label> <status>
  awk -v label="$1" -v status="$2" '$1 == label && $2 == status { n++ } END { print n + 0 }' "$RESULTS"
}

percentiles() { # <label>: "p50 / p95" in ms, over all answers of this round
  awk -v label="$1" '$1 == label { print $3 * 1000 }' "$RESULTS" | sort -n | awk '
    { t[NR] = $1 }
    function rank(p, i) { i = int(p * NR); if (i < p * NR) i++; return t[i] }
    END { if (NR == 0) print "-"; else printf "%.0f / %.0f", rank(0.50), rank(0.95) }'
}

# The gateway limits requests without a token per client address, read from X-Forwarded-For (Nginx overwrites it for
# real clients; this script connects to the loopback port directly). Addresses from 192.0.2.0/24 (reserved for
# documentation) keep the warm-up out of every real client's limit.
from() { FROM="X-Forwarded-For: 192.0.2.$1"; } # <1..254>

container_ip() { # <service>: reachable from the VM itself, not from outside
  local id
  id=$(compose ps -q "$1")
  [ -n "$id" ] || die "$1 is not running"
  docker inspect -f '{{range .NetworkSettings.Networks}}{{.IPAddress}}{{end}}' "$id"
}

sql() { # <database> <statements>
  compose exec -T postgres psql -qAt -v ON_ERROR_STOP=1 -U postgres -d "$1" <<< "$2"
}

started=$(date +%s)
: > "$REQUESTS"
curl -sf -m 10 "$GATEWAY/actuator/health" > /dev/null || die "gateway not reachable at $GATEWAY"
ORDER_SERVICE=http://$(container_ip order-service):8083

log "Products WARMUP-STOCK and WARMUP-EMPTY (catalog_db)"
ids=$(sql catalog_db "
  BEGIN;
  INSERT INTO products (sku, name, description, price) VALUES
    ('WARMUP-STOCK', 'Warm-up product', 'Used by scripts/vm/warm-up.sh after a deploy', 1.00),
    ('WARMUP-EMPTY', 'Warm-up product, sold out', 'Used by scripts/vm/warm-up.sh after a deploy', 1.00)
  ON CONFLICT (sku) DO NOTHING;
  INSERT INTO inventory (product_id, available)
  SELECT id, CASE sku WHEN 'WARMUP-STOCK' THEN 1000000 ELSE 0 END FROM products
  WHERE sku IN ('WARMUP-STOCK', 'WARMUP-EMPTY')
  ON CONFLICT (product_id) DO UPDATE SET available = EXCLUDED.available, updated_at = now();
  COMMIT;
  SELECT (SELECT id FROM products WHERE sku = 'WARMUP-STOCK') || ' ' ||
         (SELECT id FROM products WHERE sku = 'WARMUP-EMPTY');")
read -r stock_id empty_id <<< "$ids"
[[ "$stock_id" =~ ^[0-9]+$ && "$empty_id" =~ ^[0-9]+$ ]] || die "could not create the warm-up products: '$ids'"
echo "  ids $stock_id and $empty_id"
stock_order="{\"items\":[{\"productId\":$stock_id,\"quantity\":1}]}"
empty_order="{\"items\":[{\"productId\":$empty_id,\"quantity\":1}]}"

log "$USERS warm-up users register and log in"
uuid
run=${UUID:0:8}
uuid
password=$UUID
for path in register login; do
  for ((u = 1; u <= USERS; u++)); do
    from "$u"
    add "$path" "$GATEWAY/api/auth/$path" "$WORK/$path-$u.json" \
      "{\"email\":\"warmup-$run-$u@example.com\",\"password\":\"$password\"}" "$FROM"
  done
  send 4 # BCrypt is CPU-heavy
done
tokens=()
for ((u = 1; u <= USERS; u++)); do
  token=$(grep -o '"accessToken":"[^"]*"' "$WORK/login-$u.json" 2> /dev/null | cut -d'"' -f4 || true)
  [ -n "$token" ] || die "warm-up user $u could not log in. Login answers: $(cut -d' ' -f2 "$RESULTS" | sort | uniq -c | xargs)"
  tokens+=("$token")
done
echo "  done"

log "$ROUNDS rounds, at most $PARALLEL requests at once (latency p50 / p95 in ms)"
printf '  %-6s %-8s %-16s %-16s %-16s %s\n' round seconds "order 202" "sold out 409" "reads 200" unexpected
for ((round = 1; round <= ROUNDS; round++)); do
  # 100 steps, so the three kinds of requests are mixed.
  for ((i = 0; i < 100; i++)); do
    from $((i + 1))
    if ((i % 10 == 0)); then
      add read "$GATEWAY/api/products/$stock_id" /dev/null "" "$FROM"
    else
      add read "$GATEWAY/api/products?page=$((RANDOM % 500))&size=20" /dev/null "" "$FROM"
    fi
    if ((i < 40)); then # 2 per user and round: the gateway's limit is 2/s with a burst of 5
      uuid
      add order "$GATEWAY/api/orders" /dev/null "$stock_order" \
        "Authorization: Bearer ${tokens[i % USERS]}" "Idempotency-Key: $UUID"
    fi
    for ((j = 0; j < (i < 60 ? 3 : 2); j++)); do # 60 x 3 + 40 x 2 = 260
      uuid
      key=$UUID
      uuid
      add soldout "$ORDER_SERVICE/api/orders" /dev/null "$empty_order" "X-User-Id: $UUID" "Idempotency-Key: $key" \
        "traceparent: 00-${UUID//-/}-${key:0:8}${key:24:8}-00" # last 00 = not sampled
    done
  done
  round_start=$(date +%s%N)
  send "$PARALLEL"
  ms=$((($(date +%s%N) - round_start) / 1000000))
  good=$(($(count_status order 202) + $(count_status soldout 409) + $(count_status read 200)))
  unexpected=$((400 - good))
  printf '  %-6s %-8s %-16s %-16s %-16s %s\n' "$round" "$((ms / 1000)).$((ms % 1000 / 100))" \
    "$(percentiles order)" "$(percentiles soldout)" "$(percentiles read)" "$unexpected"
  if ((unexpected > 0)); then # which answers, e.g. "3 soldout 503"
    awk '!($1 == "order" && $2 == 202) && !($1 == "soldout" && $2 == 409) && !($1 == "read" && $2 == 200) {
      print $1, $2 }' "$RESULTS" | sort | uniq -c | sed 's/^/        /'
  fi
  sleep 1 # refills the 2 orders/s per user
done

# The payments of the last orders still run. Leaving them would put their load on whatever comes next.
log "Waiting until the warm-up orders are paid or declined (up to 120 s)"
for ((i = 0; ; i++)); do
  pending=$(sql order_db "SELECT count(*) FROM orders o JOIN order_items oi ON oi.order_id = o.id
    WHERE oi.product_id = $stock_id AND o.status = 'PENDING';")
  if [ "$pending" = 0 ]; then
    echo "  none pending"
    break
  fi
  if ((i >= 60)); then
    echo "  WARNING: $pending still PENDING, see the order-service and payment-service logs"
    break
  fi
  sleep 2
done

if ((unexpected > 0)); then
  die "the last round still had $unexpected unexpected answers: the services are NOT warm, or something is broken"
fi
log "Warm-up finished in $(($(date +%s) - started)) s"
