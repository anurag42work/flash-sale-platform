#!/usr/bin/env bash
# End-to-end check of the deployed platform, through the gateway (step 2.8; reused as the Day 3 smoke test).
# Run on the VM as ubuntu, after manual-deploy.sh:
#
#   bash /opt/flashsale/src/scripts/vm/e2e-flow.sh
#
# Flow: admin (created once, promoted via psql) adds a product -> a new buyer registers and logs in -> orders 2 ->
# poll until payment decided -> check the stock (CONFIRMED: taken; FAILED: given back by the saga).
# The mock provider declines 10 % of payments by default, so FAILED + stock released is also a correct outcome.
set -euo pipefail

BASE_URL=${BASE_URL:-http://127.0.0.1:8080}
APP_DIR=/opt/flashsale
# CI (scripts/ci/stack.sh) points these at its throwaway stack.
ENV_FILE=${ENV_FILE:-$APP_DIR/.env}
COMPOSE_FILE=${COMPOSE_FILE:-$APP_DIR/src/deploy/compose.yml}
ADMIN_EMAIL=e2e-admin@example.com

BODY=$(mktemp)
trap 'rm -f "$BODY"' EXIT
STATUS=

log() { printf '\n==> %s\n' "$*"; }
die() { printf '\nFAILED: %s\n' "$*" >&2; exit 1; }
uuid() { cat /proc/sys/kernel/random/uuid; }

# HTTP call: the response body goes to $BODY, the status code to $STATUS. Not used inside $( ... ), so that
# $STATUS is set in THIS shell (a subshell would lose it).
call() { # <method> <path> [json-body] [token] [extra header]
  local method=$1 path=$2 body=${3:-} token=${4:-} extra=${5:-}
  local args=(-s -o "$BODY" -w '%{http_code}' -X "$method" "$BASE_URL$path" -H 'Content-Type: application/json')
  if [ -n "$body" ]; then args+=(-d "$body"); fi
  if [ -n "$token" ]; then args+=(-H "Authorization: Bearer $token"); fi
  if [ -n "$extra" ]; then args+=(-H "$extra"); fi
  STATUS=$(curl "${args[@]}")
}

# A field of the last response, e.g. field accessToken.
field() { python3 -c "import sys, json; print(json.load(open(sys.argv[1]))[sys.argv[2]])" "$BODY" "$1"; }

expect() { # <status> <what>
  [ "$STATUS" = "$1" ] || die "$2: HTTP $STATUS $(head -c 300 "$BODY")"
}

[ -r "$ENV_FILE" ] || die "$ENV_FILE not readable: run manual-deploy.sh first (as ubuntu)"
curl -sf "$BASE_URL/actuator/health" >/dev/null || die "gateway not reachable at $BASE_URL"

# The admin's password lives in .env (added on the first run), so the same admin is reused every time.
if ! grep -q '^E2E_ADMIN_PASSWORD=' "$ENV_FILE"; then
  echo "E2E_ADMIN_PASSWORD=$(openssl rand -hex 16)" >> "$ENV_FILE"
fi
ADMIN_PASSWORD=$(grep '^E2E_ADMIN_PASSWORD=' "$ENV_FILE" | cut -d= -f2)

log "Admin: register (once) and promote to ADMIN in auth_db (public sign-up always creates USER)"
call POST /api/auth/register "{\"email\":\"$ADMIN_EMAIL\",\"password\":\"$ADMIN_PASSWORD\"}"
case "$STATUS" in
  201) echo "  registered" ;;
  409) echo "  already exists" ;;
  *) die "register admin: HTTP $STATUS $(head -c 300 "$BODY")" ;;
esac
docker compose -f "$COMPOSE_FILE" --env-file "$ENV_FILE" exec -T postgres \
  psql -q -U postgres -d auth_db -c "UPDATE users SET role = 'ADMIN' WHERE email = '$ADMIN_EMAIL'" >/dev/null
call POST /api/auth/login "{\"email\":\"$ADMIN_EMAIL\",\"password\":\"$ADMIN_PASSWORD\"}"
expect 200 "admin login (429 = login rate limit: wait a minute)"
ADMIN_TOKEN=$(field accessToken)

run=$(date +%s)
log "Admin creates product E2E-$run (10 in stock, price 10.00)"
call POST /api/products "{\"sku\":\"E2E-$run\",\"name\":\"E2E product $run\",\"price\":10.00,\"initialStock\":10}" \
  "$ADMIN_TOKEN"
expect 201 "create product"
PRODUCT_ID=$(field id)
echo "  product id $PRODUCT_ID"

BUYER_EMAIL="e2e-buyer-$run@example.com"
BUYER_PASSWORD=$(openssl rand -hex 12)
log "Buyer $BUYER_EMAIL registers and logs in"
call POST /api/auth/register "{\"email\":\"$BUYER_EMAIL\",\"password\":\"$BUYER_PASSWORD\"}"
expect 201 "register buyer"
call POST /api/auth/login "{\"email\":\"$BUYER_EMAIL\",\"password\":\"$BUYER_PASSWORD\"}"
expect 200 "buyer login"
BUYER_TOKEN=$(field accessToken)

log "Buyer orders 2 (with an Idempotency-Key)"
call POST /api/orders "{\"items\":[{\"productId\":$PRODUCT_ID,\"quantity\":2}]}" "$BUYER_TOKEN" \
  "Idempotency-Key: $(uuid)"
expect 202 "create order"
ORDER_ID=$(field id)
call GET "/api/products/$PRODUCT_ID"
echo "  order $ORDER_ID accepted (PENDING); stock now $(field available)"

log "Polling the order until payment has decided (max 60 s)"
start=$(date +%s)
status=PENDING
while [ "$status" = PENDING ] && [ $(( $(date +%s) - start )) -lt 60 ]; do
  sleep 1
  call GET "/api/orders/$ORDER_ID" "" "$BUYER_TOKEN"
  expect 200 "get order"
  status=$(field status)
done
elapsed=$(( $(date +%s) - start ))
echo "  $status after ~${elapsed} s"

case "$status" in
  CONFIRMED)
    call GET "/api/products/$PRODUCT_ID"
    available=$(field available)
    [ "$available" = 8 ] || die "CONFIRMED but stock is $available (expected 8)"
    log "PASSED: order CONFIRMED in ~${elapsed} s, stock 10 -> 8" ;;
  FAILED)
    # The saga gives the stock back asynchronously (order.failed -> catalog): allow a few seconds.
    available=
    for _ in $(seq 1 15); do
      call GET "/api/products/$PRODUCT_ID"
      available=$(field available)
      [ "$available" = 10 ] && break
      sleep 1
    done
    [ "$available" = 10 ] || die "order FAILED but stock is $available (expected 10 after the release)"
    log "PASSED: payment declined by the mock provider, order FAILED in ~${elapsed} s, stock released back to 10 (run again for a CONFIRMED one)" ;;
  *)
    die "order still $status after 60 s: look at 'docker compose -f $COMPOSE_FILE --env-file $ENV_FILE logs payment-service order-service'" ;;
esac
