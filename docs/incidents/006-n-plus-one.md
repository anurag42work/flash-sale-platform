# Incident 006: N+1 queries on the order list

| | |
|---|---|
| Status | Reproduced (step 4.4, commit 1). Fix: commit 2 |
| Service | order-service, `GET /api/orders` → `OrderService.list` → `OrderResponse.from` |
| Branch | `incident/006-n-plus-one` |
| Tests | `order-service/src/test/java/com/flashsale/order/OrderListQueryCountIT.java`, `catalog-service/src/test/java/com/flashsale/catalog/ProductListQueryCountIT.java` |
| Load test | `loadtest/order-list.js` (only `GET /api/orders?size=20`), runbook section 15 |

## Symptom
A user's order list ("My orders", 20 per page) costs one SQL statement per order on the page, on top of the page and
count queries: the database work grows with the page size, and under load every list request holds a DB connection
for all of those round trips. The baseline load test (step 4.3) doesn't call this endpoint, so it has no evidence
for or against it; `order-list.js` was written to measure exactly this request.

## How it was reproduced
- Testcontainers Postgres 16 + Kafka 3.9.1, order-service as merged in step 4.3 (main `6711d4f`).
- One user with 20 orders of 2 items each (saved through the repository), then `GET /api/orders?size=20` through
  the real HTTP endpoint.
- SQL statements counted with Hibernate's statistics (`hibernate.generate_statistics=true`, test only): the number of
  statements Hibernate prepared during the request. JdbcClient code (outbox relay, saga) is not counted, so the
  background jobs don't disturb the number.
- Expected (what the test asserts): at most 3 statements for the page (page + count + items of the whole page).
- Command:
  ```
  ./mvnw -pl order-service -am clean verify -Dit.test=OrderListQueryCountIT -Dtest=none \
         -Dsurefire.failIfNoSpecifiedTests=false -Dfailsafe.failIfNoSpecifiedTests=false
  ```

## Evidence (measured 2026-12-01, before the fix)
Machine: laptop, Intel i5-8265U (4 cores), 8 GB RAM, Windows 11, Docker/WSL2 capped at 3 GB.

```
=== INCIDENT 006: GET /api/orders?size=20 -> 22 SQL statements (expected <= 3) ===
```
22 = 1 page query + 1 count query + **20 item queries** (one per order). The second test of the class (page complete,
newest first, items and totals right) passes: the result is correct, only the cost is wrong.

**Product list: no N+1** (the "prove it isn't happening" half of the incident): `GET /api/products?size=50` → **2**
statements (page + count) for 50 products. `Product` has no associations; the detail endpoint adds one inventory
query. `ProductListQueryCountIT` keeps this true.

Load test on the VM (before the fix): _to be filled from the `order-list.js` runs (50 and 100 RPS)_.

## Root cause
`Order.items` is a lazy `@OneToMany`. `findByUserIdOrderByCreatedAtDesc(userId, pageable)` loads only the orders;
`OrderResponse.from(order)` then touches `order.getItems()` for each order, and Hibernate loads each collection
with its own `SELECT ... FROM order_items WHERE order_id = ?`. The lazy load was left in on purpose in step 1.4 (see
the comment on `OrderService.list` and `docs/todo.md` "Deliberate").

The obvious fixes have a trap: `JOIN FETCH o.items` (or an `@EntityGraph`) on the **paged** query makes Hibernate
fetch all of the user's orders and page in memory (warning HHH90003004), because `LIMIT` can't be applied to rows of
a collection join.

## Fix
_Commit 2._

## Before / after
_Filled after the fix: statements per page (test), and p50/p95/p99 + VM CPU from `order-list.js` at 50 and 100 RPS._
