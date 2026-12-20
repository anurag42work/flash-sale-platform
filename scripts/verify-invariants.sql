-- Invariants after a flash-sale or volume run (step 5.1). Run it with scripts/vm/verify-invariants.sh (VM), which
-- also checks Kafka. Read-only: SELECTs only.
--
-- psql variables (-v): stock = units the flash product started with (flash-sale-seed.sh STOCK, default 100),
-- sku = the flash product's SKU ('' = the newest FLASH- product), one_order = 1 when every user buys the product at
-- most once (flash sale), 0 when users buy it many times (failure drills: baseline.js users) = duplicate check skipped.
-- One database per service, so no SQL joins across them: each value is read with \gset in its own database and
-- compared at the end. Run it when the system is quiet (>= 1 minute after the run): a FAILED order's stock comes back
-- through Kafka (order.failed -> catalog), so right after the run the stock sum can still be in flight.
\set ON_ERROR_STOP 1
\pset footer off

\connect catalog_db
-- No row = no FLASH- product: psql stops here with "no rows returned for \gset".
SELECT p.id AS flash_id, p.sku AS flash_sku, i.available AS flash_available
FROM products p JOIN inventory i ON i.product_id = p.id
WHERE (:'sku' = '' AND p.sku LIKE 'FLASH-%') OR p.sku = :'sku'
ORDER BY p.id DESC LIMIT 1 \gset
-- Impossible since V2 (CHECK available >= 0); checked anyway, it is the overselling invariant (incident 001).
SELECT count(*) AS negative_rows FROM inventory WHERE available < 0 \gset
-- Reserved, but no order.created yet (incident 015). In a quiet system these belong to no order (a crash, or a release
-- that failed): the units come back when the reservation expires (15 minutes), so they are waiting, not lost.
SELECT coalesce(sum(quantity), 0) AS awaiting_expiry FROM reservations
WHERE product_id = :flash_id AND status = 'RESERVED' \gset
-- The expiry job runs every minute, so a reservation still open 5 minutes after its TTL means the job doesn't work.
SELECT count(*) AS overdue_reservations FROM reservations
WHERE status = 'RESERVED' AND expires_at < now() - interval '5 minutes' \gset

\connect order_db
-- Orders that hold the flash product's stock: every status except FAILED (a FAILED order's stock is released by
-- catalog). An order that ran out of stock is never saved (409 before the save), so it is not in this table.
SELECT coalesce(sum(oi.quantity) FILTER (WHERE o.status <> 'FAILED'), 0) AS held_units,
       coalesce(sum(oi.quantity) FILTER (WHERE o.status = 'CONFIRMED'), 0) AS confirmed_units,
       count(*) FILTER (WHERE o.status = 'CONFIRMED') AS confirmed_orders,
       count(*) FILTER (WHERE o.status = 'PENDING') AS pending_orders,
       count(*) FILTER (WHERE o.status = 'FAILED') AS failed_orders,
       count(DISTINCT o.user_id) AS buyers
FROM orders o JOIN order_items oi ON oi.order_id = o.id
WHERE oi.product_id = :flash_id \gset
-- Each k6 user buys the flash product once (one Idempotency-Key, sent once or twice). A second order for the same
-- user = a duplicate the idempotency check let through. (The idempotency_keys primary key itself makes a duplicate
-- (user_id, idem_key) row impossible, so counting those would prove nothing.)
SELECT count(*) AS duplicate_buyers FROM (
  SELECT o.user_id FROM orders o JOIN order_items oi ON oi.order_id = o.id
  WHERE oi.product_id = :flash_id GROUP BY o.user_id HAVING count(*) > 1) d \gset
-- The order and its COMPLETED key are saved in one transaction (incident 019), so an unfinished key whose order exists
-- is impossible; a retry that takes such a key over would create a second order. Keys from before V8 have no order_id
-- and are not counted.
SELECT count(*) AS unfinished_keys_with_order FROM idempotency_keys k JOIN orders o ON o.id = k.order_id
WHERE k.status = 'IN_PROGRESS' \gset
-- Left behind by a request that died before its order was saved. Harmless: a retry takes the key over after 1 minute,
-- else the 24 h cleanup removes it. Printed as information, not checked.
SELECT count(*) AS abandoned_keys FROM idempotency_keys
WHERE status = 'IN_PROGRESS' AND updated_at < now() - interval '1 minute' \gset
SELECT count(*) AS order_outbox_old FROM outbox
WHERE sent_at IS NULL AND created_at < now() - interval '1 minute' \gset
SELECT count(*) AS order_outbox_unsent FROM outbox WHERE sent_at IS NULL \gset

\connect payment_db
SELECT count(*) AS payment_outbox_old FROM outbox
WHERE sent_at IS NULL AND created_at < now() - interval '1 minute' \gset
SELECT count(*) AS payment_outbox_unsent FROM outbox WHERE sent_at IS NULL \gset

\echo
\echo 'Flash product' :flash_sku '(id' :flash_id '), started with' :stock 'units'
SELECT :'flash_available'::int AS available_now, :'held_units'::int AS held_by_orders,
       :'awaiting_expiry'::int AS awaiting_expiry,
       :'confirmed_orders'::int AS confirmed, :'pending_orders'::int AS pending, :'failed_orders'::int AS failed,
       :'buyers'::int AS buyers;

SELECT name AS "check", actual, expected, CASE WHEN ok THEN 'PASS' ELSE 'FAIL' END AS result
FROM (VALUES
  ('catalog: products with available < 0', :'negative_rows', '0', :negative_rows = 0),
  ('flash: available + held by orders + awaiting expiry = start stock',
     (:flash_available + :held_units + :awaiting_expiry)::text, :'stock',
     :flash_available + :held_units + :awaiting_expiry = :stock),
  ('catalog: reservations open > 5 min after their TTL', :'overdue_reservations', '0', :overdue_reservations = 0),
  ('flash: confirmed units <= start stock', :'confirmed_units', '<= ' || :'stock', :confirmed_units <= :stock),
  ('flash: users with more than one order', :'duplicate_buyers',
     CASE WHEN :one_order = 1 THEN '0' ELSE 'skipped' END, :one_order = 0 OR :duplicate_buyers = 0),
  ('order: idempotency keys IN_PROGRESS although the order exists', :'unfinished_keys_with_order', '0',
     :unfinished_keys_with_order = 0),
  ('order: outbox rows unsent > 1 min', :'order_outbox_old', '0', :order_outbox_old = 0),
  ('payment: outbox rows unsent > 1 min', :'payment_outbox_old', '0', :payment_outbox_old = 0)
) AS t(name, actual, expected, ok);
\echo 'Outbox rows unsent right now (any age): order' :order_outbox_unsent ', payment' :payment_outbox_unsent
\echo 'Abandoned idempotency keys (a retry takes them over, else deleted after 24 h):' :abandoned_keys
