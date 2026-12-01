#!/usr/bin/env bash
# Query plans of the list endpoints on the real data (incident 007, docs/incidents/007-missing-index.md). Run on the
# VM as ubuntu, before and after the index migration:
#
#   bash /opt/flashsale/src/scripts/vm/explain-queries.sh
#
# Before this script is merged (VM checkout without it): copy it to the home folder and point ROOT at the checkout
# (don't copy it into /opt/flashsale/src: an untracked file there can make the next deploy's checkout fail):
#   ROOT=/opt/flashsale/src bash ~/explain-queries.sh
#
# Read-only: EXPLAIN ANALYZE runs the SELECTs (no writes), the rest reads statistics views.
# Prints for order_db: size of orders, its indexes, the plan + time of the order list's page and count query for one
# real user (the owner of the newest order: a load-test user with ~20 orders), and the scan counters of orders
# (run it before and after a load test: the difference in seq_scan / idx_scan is what the test did).
# For catalog_db: the plan of a deep product-list page and its count (what baseline.js requests).
set -euo pipefail

ROOT=${ROOT:-$(cd "$(dirname "$0")/../.." && pwd)}
ENV_FILE=${ENV_FILE:-/opt/flashsale/.env}

# shellcheck source=scripts/vm/lib.sh
. "$ROOT/scripts/vm/lib.sh"
compose() { compose_with "$ROOT" --env-file "$ENV_FILE" "$@"; }

log "order_db: orders"
compose exec -T postgres psql -q -v ON_ERROR_STOP=1 -U postgres -d order_db <<'SQL'
\pset footer off
SELECT count(*) AS orders, count(DISTINCT user_id) AS users,
       pg_size_pretty(pg_relation_size('orders')) AS table_size,
       pg_size_pretty(pg_indexes_size('orders')) AS indexes_size
FROM orders;
SELECT indexname, indexdef FROM pg_indexes WHERE tablename = 'orders' ORDER BY indexname;
SELECT user_id AS uid FROM orders ORDER BY created_at DESC LIMIT 1 \gset
\echo
\echo 'Page query (GET /api/orders?size=20) for user' :uid
EXPLAIN (ANALYZE, BUFFERS)
SELECT o1_0.id, o1_0.created_at, o1_0.failure_reason, o1_0.status, o1_0.total_amount, o1_0.updated_at, o1_0.user_id
FROM orders o1_0
WHERE o1_0.user_id = :'uid'
ORDER BY o1_0.created_at DESC
FETCH FIRST 20 ROWS ONLY;
\echo 'Count query (same request)'
EXPLAIN (ANALYZE, BUFFERS)
SELECT count(o1_0.id) FROM orders o1_0 WHERE o1_0.user_id = :'uid';
\echo 'Scan counters of orders since the last stats reset (compare two runs of this script)'
SELECT seq_scan, seq_tup_read, idx_scan, n_live_tup, now()::timestamp(0) AS at
FROM pg_stat_user_tables WHERE relname = 'orders';
SQL

log "catalog_db: product list (page 50 of 100 per page, sort id desc) and its count"
compose exec -T postgres psql -q -v ON_ERROR_STOP=1 -U postgres -d catalog_db <<'SQL'
\pset footer off
EXPLAIN (ANALYZE, BUFFERS)
SELECT * FROM products p1_0 ORDER BY p1_0.id DESC OFFSET 5000 ROWS FETCH FIRST 100 ROWS ONLY;
EXPLAIN (ANALYZE, BUFFERS)
SELECT count(p1_0.id) FROM products p1_0;
SQL
