#!/usr/bin/env bash
# The flash-sale product (step 5.1, docs/deploy/oracle-vm.md section 16). Run on the VM as ubuntu, before EVERY
# flash-sale run:
#
#   bash /opt/flashsale/src/scripts/vm/flash-sale-seed.sh
#
# Inserts ONE new product, SKU FLASH-<UTC date-time>, with STOCK units (default 100), directly with SQL like
# loadtest-seed.sh (the API would need an admin token). Prints its id: pass it to k6 as -e PRODUCT_ID=<id>.
# A NEW product per run, not a reset of the old one: the invariant check (verify-invariants.sh) compares the stock
# with the orders for this product, and orders of an earlier run would break that sum.
# Data only, no schema change: the tables come from catalog's Flyway migrations.
set -euo pipefail

ROOT=$(cd "$(dirname "$0")/../.." && pwd)
ENV_FILE=${ENV_FILE:-/opt/flashsale/.env}
STOCK=${STOCK:-100}

# shellcheck source=scripts/vm/lib.sh
. "$ROOT/scripts/vm/lib.sh"
compose() { compose_with "$ROOT" --env-file "$ENV_FILE" "$@"; }

[[ "$STOCK" =~ ^[0-9]+$ && "$STOCK" -ge 1 && "$STOCK" -le 1000000 ]] || die "STOCK must be a number from 1 to 1000000"
SKU="FLASH-$(date -u +%Y%m%d-%H%M%S)"

log "Creating flash-sale product $SKU with $STOCK units (catalog_db)"
compose exec -T postgres psql -q -v ON_ERROR_STOP=1 -U postgres -d catalog_db \
  -v sku="$SKU" -v stock="$STOCK" <<'SQL'
BEGIN;
INSERT INTO products (sku, name, description, price)
VALUES (:'sku', 'Flash sale product', 'Seeded for the flash-sale test (step 5.1)', 19.99);
INSERT INTO inventory (product_id, available)
SELECT id, :stock FROM products WHERE sku = :'sku';
COMMIT;
\pset footer off
SELECT p.id AS product_id, p.sku, i.available
FROM products p JOIN inventory i ON i.product_id = p.id
WHERE p.sku = :'sku';
SQL
echo "  done: k6 run ... -e PRODUCT_ID=<product_id above> -e STOCK=$STOCK loadtest/flash-sale.js"
echo "  after the run: STOCK=$STOCK bash /opt/flashsale/src/scripts/vm/verify-invariants.sh"
