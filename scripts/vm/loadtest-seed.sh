#!/usr/bin/env bash
# Test data for load tests (step 4.3, docs/deploy/oracle-vm.md section 15). Run on the VM as ubuntu:
#
#   bash /opt/flashsale/src/scripts/vm/loadtest-seed.sh
#
# Inserts 10 000 products (SKU LOAD-00001 ... LOAD-10000) with 1 000 000 units each into catalog_db, directly with
# SQL (one generate_series statement, like catalog's dev seed): the API would need an admin token and 10 000 calls.
# Safe to run again: existing LOAD- products are kept and their stock is set back to 1 000 000 (run it before each
# load test, so no run starts with stock used up by the one before).
# Data only, no schema change: the tables come from catalog's Flyway migrations.
set -euo pipefail

ROOT=$(cd "$(dirname "$0")/../.." && pwd)
ENV_FILE=${ENV_FILE:-/opt/flashsale/.env}
PRODUCTS=${PRODUCTS:-10000}
STOCK=${STOCK:-1000000}

# shellcheck source=scripts/vm/lib.sh
. "$ROOT/scripts/vm/lib.sh"
compose() { compose_with "$ROOT" --env-file "$ENV_FILE" "$@"; }

[[ "$PRODUCTS" =~ ^[0-9]+$ && "$PRODUCTS" -le 99999 ]] || die "PRODUCTS must be a number up to 99999"
[[ "$STOCK" =~ ^[0-9]+$ && "$STOCK" -le 2000000000 ]] || die "STOCK must be a number (inventory.available is int)"

log "Seeding $PRODUCTS load-test products with $STOCK units each (catalog_db)"
compose exec -T postgres psql -q -v ON_ERROR_STOP=1 -U postgres -d catalog_db \
  -v products="$PRODUCTS" -v stock="$STOCK" <<'SQL'
BEGIN;
INSERT INTO products (sku, name, description, price)
SELECT 'LOAD-' || lpad(g::text, 5, '0'),
       'Load test product ' || g,
       'Seeded for load tests (step 4.3)',
       round((5 + (g % 500) * 1.37)::numeric, 2)
FROM generate_series(1, :products) AS g
ON CONFLICT (sku) DO NOTHING;
INSERT INTO inventory (product_id, available)
SELECT id, :stock FROM products WHERE sku LIKE 'LOAD-%'
ON CONFLICT (product_id) DO UPDATE SET available = EXCLUDED.available, updated_at = now();
COMMIT;
\pset footer off
SELECT count(*) AS load_products, min(p.id) AS first_id, max(p.id) AS last_id, min(i.available) AS min_stock
FROM products p JOIN inventory i ON i.product_id = p.id
WHERE p.sku LIKE 'LOAD-%';
SQL
echo "  done: k6 picks its product ids from the API (newest products first)"
