# Incident 006: N+1 queries on the order list

| | |
|---|---|
| Status | Fixed (PR #30, 2026-12-01). Before/after measured: 22 → 3 statements, less CPU, latency unchanged at this load |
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
| 50 RPS: p50 / p95 / p99, errors | 52 / 244 / 420 ms, 0.00 % | 50 / 153 / 443 ms, 0.00 % (17 dropped) |
| 50 RPS: VM CPU busy | 50 % | 47 % |
| 100 RPS: p50 / p95 / p99, errors | 50 / 147 / 252 ms, 0.00 % | 54 / 332 / 650 ms, 0.00 % |
| 100 RPS: VM CPU busy | 67 % | 59 % |
| order-service CPU in the hold (Grafana, 100 RPS) | ~17-19 % | ~12 % |
| order-service `GET /api/orders` p95, server side (Grafana) | ~15-45 ms | ~10-40 ms |
| order-service Hikari (100 RPS) | active 1-3, pending 0 | active 0-2, pending 0, except **one sample near the end: 10 active, 13 pending** |

After runs: 2026-12-01 UTC, VM on the merge of PR #30, same steps and order (redeploy, 50, then 100). Raw data
`loadtest/results/2026-12-01-1636Z-order-list-50rps.json`, `...-1652Z-order-list-100rps.json`; screenshots
`docs/img/006-after-<50|100>rps-*.png`.

**Conclusion (what was measured, not what was hoped):**
- **Proven:** 22 → 3 SQL statements per page (test). At 100 RPS that is ~2 200 → ~300 statements/s.
- **Visible in the load test:** less CPU. order-service ~17-19 % → ~12 % of its CPUs at 100 RPS (Grafana), VM CPU busy
  67 → 59 % at 100 RPS and 50 → 47 % at 50 RPS.
- **Not visible: latency.** The server-side p95 of the order list was already ~15-45 ms and stays in the same range.
  The end-to-end k6 percentiles are dominated by things other than this query: warm-up after the redeploy, the
  internet path, and short slow moments. The 100 RPS after-run p95 (332 ms) is **worse** than before (147 ms)
  because of short slow moments in the hold (gateway/order p99 up to ~100-150 ms in Grafana) and a Hikari spike
  near the end (10 active, 13 waiting, one sample). The fix makes each request do less database work, so it can't
  cause that; the cause is open (candidates: a VM/Postgres stall, a GC pause, a scheduled job). k6 runs of 3 minutes
  vary more between runs than this fix changes latency.
- **Repeat of 100 RPS** (third run of a 200 → 150 → 100 series, warm JVMs): p50/p95/p99 50 / 235 / 493 ms, VM CPU
  61 %. So three 100 RPS runs gave p95 147 (before), 332 and 235 ms (after): the run-to-run spread is far bigger than
  any latency effect of the fix, while VM CPU is stable (67 before; 59 and 61 after). Inside the services the
  order list stays at tens of ms (Grafana), so most of k6's tail is outside them (internet path, Nginx/TLS, laptop).
  For latency claims use the server-side p95 from Grafana; k6 end-to-end numbers only for capacity.
- So at this load, N+1 cost CPU, not latency. It would matter for latency with a remote database (one network round
  trip per query), larger pages, or a CPU-bound VM (the 200 RPS baseline was at 98 % CPU).

## Capacity of the order list after the fix (2026-12-01)
Runs in this order: 200, 150, 100 RPS (screenshots `docs/img/006-after-200-150-100rps-*.png`,
`006-after-gc-last-hour.png`).

| Target | Achieved | Dropped | p50 / p95 / p99 | VM CPU | Result |
|---|---|---|---|---|---|
| 200 | 194.6 | 1103 | 524 / 2694 / 3714 ms | 97 % | **FAILED** (p95 threshold) |
| 150 | 150.0 | 0 | 58 / 239 / 486 ms | 77 % | passed |
| 100 | 100.0 | 0 | 50 / 235 / 493 ms | 61 % | passed |

At 200 RPS (Grafana): the VM CPU is full (97 %), **order-service Hikari pending up to ~190** (pool of 10; ~190 =
nearly all of Tomcat's 200 request threads waiting for a connection), order-list p95 inside order-service 1.6-2.3 s,
gateway GC up to ~13 % of the time. Same shape as the catalog pool in the 4.3 baseline at 200 RPS.

Breaking point of the order list: between 150 (passes) and 200 RPS (fails), on CPU with the DB pool as the queue.
Each request still runs the page query and a `count(*)` on `orders` filtered by `user_id`, and there is **no index
on `orders(user_id, created_at)`** (left out on purpose for incident 007): both are full scans of a table that
every load-test run makes bigger. That work runs in Postgres, which the per-JVM CPU chart doesn't show. Incident 007
starts from here: `EXPLAIN ANALYZE` of both queries on the VM, then the index, then the same 200 RPS run.
