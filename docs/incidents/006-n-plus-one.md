# Incident 006: N+1 queries on the order list

| | |
|---|---|
| Status | Reproduced (step 4.4, commit 1). Fixed in commit 2; "after" load test pending |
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

**Load test on the VM, before the fix** (2026-12-01 UTC, VM on main `6711d4f`, laptop i5-8265U as k6 client, runbook
15 with `order-list.js`; raw data `loadtest/results/2026-12-01-1345Z-order-list-50rps.json` and
`...-1356Z-order-list-100rps.json`):

| Target | Achieved (hold) | Dropped | p50 | p95 | p99 | Errors | VM CPU busy (hold) |
|---|---|---|---|---|---|---|---|
| 50 RPS | 50.0 | 0 | 52 ms | 244 ms | 420 ms | 0.00 % | 50 % |
| 100 RPS | 100.0 | 0 | 50 ms | 147 ms | 252 ms | 0.00 % | 67 % |

k6 times are end to end from the laptop (internet, Nginx, gateway, order-service) and include the 1-minute ramp.

Grafana during the runs (screenshots `docs/img/006-before-<50|100>rps-*.png`; values read from the charts):
- **order-service** `GET /api/orders` p95 (server side): about 15-30 ms at 50 RPS, about 25-45 ms at 100 RPS.
- **CPU** (1 = all CPUs of the container): order-service ~10-20 % at 50 RPS, ~17-19 % at 100 RPS; gateway close
  behind (~10-16 %). Both runs start with a spike (setup: BCrypt in auth, 1 000 orders through catalog/payment).
- **Hikari**, order-service: active 0-1 at 50 RPS, 1-3 at 100 RPS, **pending 0** in both runs.
- The 50 RPS run was the first after the redeploy in runbook step 3: the latency chart shows p99 above 1 s for the
  first ~1.5 minutes (cold JVMs), which is why its k6 p95/p99 are higher than at 100 RPS. The "after" runs must use
  the same order (redeploy, 50, then 100) to be comparable.

**What this says:** at 50 and 100 RPS the N+1 is **not a bottleneck**. Postgres runs on the same VM, so each of the
20 extra round trips is short, and the pool never queues. The cost is real but small at this size: 22 instead of 3
statements per request = about 2 200 statements/s instead of 300 at 100 RPS, paid in order-service CPU and connection
hold time. It would show at higher RPS, larger pages, or a database on another host (network round trip per query).

## Root cause
`Order.items` is a lazy `@OneToMany`. `findByUserIdOrderByCreatedAtDesc(userId, pageable)` loads only the orders;
`OrderResponse.from(order)` then touches `order.getItems()` for each order, and Hibernate loads each collection
with its own `SELECT ... FROM order_items WHERE order_id = ?`. The lazy load was left in on purpose in step 1.4 (see
the comment on `OrderService.list` and `docs/todo.md` "Deliberate").

The obvious fixes have a trap: `JOIN FETCH o.items` (or an `@EntityGraph`) on the **paged** query makes Hibernate
fetch all of the user's orders and page in memory (warning HHH90003004), because `LIMIT` can't be applied to rows of
a collection join.

## Fix
Two queries instead of N+1 ([decision 017](../decisions/017-n-plus-one-fetch.md)):
1. The paged query is unchanged: only `orders` rows, so `LIMIT` and the count stay in SQL.
2. New `OrderRepository.fetchItems(ids)`: `select distinct o from Order o left join fetch o.items where o.id in :ids`,
   called by `OrderService.list` in the same read-only transaction. The page's orders are already in the persistence
   context, so Hibernate fills their item collections; mapping to `OrderResponse` no longer loads anything.

Not chosen: `JOIN FETCH` on the paged query (in-memory paging, see Root cause) and `@BatchSize` (works, but hidden and
tied to the page size).

## Before / after
| Measure | Before | After |
|---|---|---|
| SQL statements, `GET /api/orders?size=20` (`OrderListQueryCountIT`, laptop, 2026-12-01) | 22 | **3** |
| 50 RPS: p50 / p95 / p99, errors | 52 / 244 / 420 ms, 0.00 % | _from the after run_ |
| 50 RPS: VM CPU busy | 50 % | _from the after run_ |
| 100 RPS: p50 / p95 / p99, errors | 50 / 147 / 252 ms, 0.00 % | _from the after run_ |
| 100 RPS: VM CPU busy | 67 % | _from the after run_ |
| order-service CPU / Hikari active (Grafana, 100 RPS) | ~17-19 % / 1-3 | _from the after run_ |
