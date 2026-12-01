-- Incident 007: the order list (GET /api/orders) filters by user_id and sorts by created_at. Without this index both
-- of its statements (page + count) read the whole orders table (docs/incidents/007-missing-index.md).
-- Equality column first, then the sort column: the page query reads this user's newest 20 entries in index order
-- (Postgres reads a btree backwards for DESC, so no DESC here) and stops; the count reads only this user's entries.
-- Plain CREATE INDEX (not CONCURRENTLY): it blocks inserts into orders while it builds, which is milliseconds for
-- the ~21 000 rows on the VM (docs/decisions/018-orders-index.md).
CREATE INDEX idx_orders_user_id_created_at ON orders (user_id, created_at);
