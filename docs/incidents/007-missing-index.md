# Incident 007: missing index on the order list

| | |
|---|---|
| Status | Reproducing (step 4.4, commit 1). Fix: commit 2 |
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

**VM, before the fix:** _`explain-queries.sh` output (row count, plans with actual time and buffers, scan counters)._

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
_Commit 2._

## Before / after
_Filled after the fix._
