# Incident 007: missing index on the order list

| | |
|---|---|
| Status | Reproduced (commit 1). Fixed in commit 2 (V7 index); VM after-measurements pending |
| Service | order-service, `GET /api/orders` → `OrderRepository.findByUserIdOrderByCreatedAtDesc` (page + count query) |
| Branch | `incident/007-missing-index` |
| Test | `order-service/src/test/java/com/flashsale/order/OrderListQueryPlanIT.java` |
| VM evidence | `scripts/vm/explain-queries.sh` (plans, times, scan counters on the real data) |
| Load test | `loadtest/order-list.js`, same runs as incident 006 |

## Symptom
At 200 RPS the order list fails (incident 006 capacity runs, 2026-12-01, after the N+1 fix): 194.6 of 200 RPS
achieved, 1103 dropped, p95 2694 ms, VM CPU 97 %, order-service's pool of 10 connections the queue (~190 threads
waiting), order-list p95 inside order-service 1.6-2.3 s. At 150 RPS it passes (p95 239 ms, CPU 77 %).
A full pool means each connection is held too long: the question is what the database does per request.

## How it was reproduced
- **Test** `OrderListQueryPlanIT` (Testcontainers Postgres 16): 50 000 orders for 500 users (100 each, one
  `generate_series` insert), `ANALYZE`, then `EXPLAIN` of the two statements for one user. Asserts the plan has no
  `Seq Scan on orders`. The SQL is copied from Hibernate's logged statements (the page query has no `offset` on the
  first page: `... order by o1_0.created_at desc fetch first ? rows only`). The test deletes its rows afterwards
  (the container is reused).
  ```
  ./mvnw -pl order-service -am verify -Dit.test=OrderListQueryPlanIT -Dtest=none \
         -Dsurefire.failIfNoSpecifiedTests=false -Dfailsafe.failIfNoSpecifiedTests=false
  ```
  Why the plan and not a time limit: with the same data and statistics the plan is the same on every machine; a
  "faster than X ms" assert would be flaky on the laptop and in CI.
- **VM**: `scripts/vm/explain-queries.sh` (read-only): size of `orders`, `EXPLAIN (ANALYZE, BUFFERS)` of both
  statements for a real load-test user, scan counters.

## Evidence
**Test, before the fix** (2026-12-01, laptop i5-8265U, Docker/WSL2 3 GB): both tests fail.
```
=== INCIDENT 007: plan with 50000 orders ===
Limit  (cost=1196.66..1196.71 rows=20 width=209)
  ->  Sort  (cost=1196.66..1196.91 rows=100 width=209)
        Sort Key: created_at DESC
        ->  Seq Scan on orders o1_0  (cost=0.00..1194.00 rows=100 width=209)
              Filter: (user_id = '...'::uuid)

Aggregate  (cost=1762.25..1762.26 rows=1 width=8)
  ->  Seq Scan on orders o1_0  (cost=0.00..1762.00 rows=100 width=16)
        Filter: (user_id = '...'::uuid)
```
To return 20 rows (and count 100), Postgres reads all 50 000 rows twice and sorts the user's 100 rows. The cost
numbers are the planner's estimate, not time: the real time on the VM comes from `explain-queries.sh` below.

**VM, before the fix** (2026-12-01 18:08 UTC, main `f212332`, after the incident 006 load tests):
- `orders`: **20 986 rows**, 1 157 users, table 2 224 kB, indexes 1 152 kB (primary key + partial PENDING index).
- Page query for a load-test user with 20 orders: `Seq Scan on orders` → `Rows Removed by Filter: 20966` → `Sort` →
  `Limit`. **1.700 ms**, 278 pages, all from memory (`shared hit=278`).
- Count query: `Seq Scan on orders`, `Rows Removed by Filter: 20966`. **1.553 ms**, 278 pages.
- Scan counters since the last stats reset: `seq_scan` 313 695, `seq_tup_read` 5 798 487 893 (5.8 billion rows
  read by full scans).

**What this says:** one request is fast (about 3.3 ms in Postgres for both statements) because the table is small and
cached. The cost is the repetition: at 200 RPS that is 400 full scans/s, ~8.4 million rows read per second and
roughly 0.65 s of Postgres CPU per second (calculated from the measured times; Postgres CPU itself wasn't measured)
on a 2-core VM that was at 97 %. It also grows with the table, which every test run makes bigger.

**Checked, not a missing index:** the catalog product list uses `Index Scan Backward using products_pkey`; a deep
page (offset 5000) reads the 5 100 rows it skips (1.199 ms), and its count reads all 10 005 products (1.672 ms). That
is the cost of `OFFSET` and of counting a whole table, which an index doesn't remove (decision 018, "Not changed").

## Root cause
Every order-list request runs two statements on `orders`, both filtered by `user_id`:
```sql
select ... from orders where user_id = ? order by created_at desc fetch first 20 rows only;  -- the page
select count(id) from orders where user_id = ?;                                              -- total pages
```
`orders` has only its primary key and the partial index `idx_orders_pending_created_at` (PENDING orders, for
reconciliation). Neither helps a filter on `user_id`, so Postgres reads the whole table for both statements, and
sorts the user's rows for the page. The index was left out on purpose in step 1.1 (design.md decision 6) to
measure this incident. The cost grows with the table, not with the user: every load-test run adds ~1 000 orders.

## Fix
Flyway `V7__orders_user_id_created_at_index.sql`:
```sql
CREATE INDEX idx_orders_user_id_created_at ON orders (user_id, created_at);
```
Equality column first, sort column second. Plain `CREATE INDEX`, not `CONCURRENTLY`: the table is small enough to
build in a normal migration ([decision 018](../decisions/018-orders-index.md) has the trade-offs).

**Test, after the fix** (same laptop, same 50 000 orders): both tests pass.
```
Limit  (cost=0.41..75.16 rows=20 width=209)
  ->  Index Scan Backward using idx_orders_user_id_created_at on orders o1_0  (cost=0.41..374.16 rows=100 width=209)
        Index Cond: (user_id = '...'::uuid)

Aggregate  (cost=311.00..311.01 rows=1 width=8)
  ->  Bitmap Heap Scan on orders o1_0  (cost=9.19..310.75 rows=100 width=16)
        Recheck Cond: (user_id = '...'::uuid)
        ->  Bitmap Index Scan on idx_orders_user_id_created_at  (cost=0.00..9.16 rows=100 width=0)
              Index Cond: (user_id = '...'::uuid)
```
The page query has no Sort any more (the index returns the rows in date order) and stops after 20 entries; the count
reads only this user's entries. Planner cost of the page: 1196 → 75 (an estimate, not time).

## Before / after
| Measure | Before | After |
|---|---|---|
| Plan, page query (test) | Seq Scan + Sort | Index Scan Backward, no Sort |
| Plan, count query (test) | Seq Scan | Bitmap Index Scan |
| VM page query: time / pages | 1.700 ms / 278 | _`explain-queries.sh` after deploy_ |
| VM count query: time / pages | 1.553 ms / 278 | _after deploy_ |
| VM migration time (Flyway log) | – | _after deploy_ |
| `order-list.js` 200 RPS: achieved, p95, VM CPU, order Hikari pending | 194.6, 2694 ms, 97 %, ~190 (incident 006 run) | _after deploy_ |
| `order-list.js` 100 RPS: VM CPU, server-side p95 | 59-61 %, ~10-40 ms (incident 006 runs) | _after deploy_ |
