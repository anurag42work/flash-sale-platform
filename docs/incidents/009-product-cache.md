# Incident 009: product reads hit the database every time

| | |
|---|---|
| Status | **Fixed** (2026-12-03, PR #37, `493ff60`). Tests green; VM same day: 200 RPS baseline passes (p95 112-116 ms, 0 errors, CPU 81-82 %; before p95 1420 ms, 1.24 % errors) |
| Service | catalog-service (product list + product detail), Redis (shared with the gateway's rate limiter) |
| Branch | `incident/009-product-cache` |
| Tests | `catalog-service/.../ProductCacheIT.java`, `catalog-service/.../ProductCacheRedisDownIT.java` |
| Decision | 020 (with the fix) |
| VM evidence | `scripts/vm/pool-evidence.sh <start> <end>`, `scripts/vm/explain-queries.sh` (catalog part) |
| Load test | `loadtest/baseline.js` 200 RPS (80 % product list, random page of ~500, 10 % detail, 10 % order) |

## Symptom
- 4.3 baseline, 200 RPS (2026-11-30): FAILED, p95 3302 ms, VM CPU 98 %. catalog-service had all 10 connections in
  use and up to 190 threads waiting for one.
- After incident 008 (2026-12-02): the wait is bounded at 2 s, so the same overload shows up as 503s instead: run 1
  6.71 % errors (catalog 503 × 3914, 4138 pool timeouts), run 2 0.46 % (310 timeouts). Both FAILED.
- Incident 008's evidence: catalog borrows a connection 170-187 times a second and holds it ~44-46 ms per borrow,
  so ~8 of its 10 connections are busy on average (Little's law). Every burst fills the pool.

## Why every read reaches the database
`GET /api/products?page=N&size=20` (80 % of the baseline's requests) runs two queries on every request: the page
(`ORDER BY id OFFSET N*20 FETCH FIRST 20`) and a `count(*)` over all active products (more than 10 000 rows). Both
answers are the same for every user until a product is created or changed, which happens rarely (admin only). The
detail (`GET /api/products/{id}`, 10 %) reads the product row and its stock row.

Nothing is cached: no Redis client in catalog-service, no HTTP cache headers. 10 000 users reading page 3 cost
10 000 identical query pairs.

**Query cost on the VM** (`scripts/vm/explain-queries.sh`, 2026-12-03 10:01 UTC, 10 005 products, idle database):

| Query | Plan | Time |
|---|---|---|
| Page 50 of 100 per page, `ORDER BY id DESC OFFSET 5000` | Index Scan Backward on `products_pkey`, reads 5100 rows to return 100 | 1.21 ms (+ 0.88 ms planning) |
| `count(p1_0.id)` | Seq Scan, 10 005 rows | 1.61 ms |

Each query is cheap on its own (~3 ms for the pair). Under load, though, catalog holds a connection ~44 ms per
borrow (incident 008): most of that is waiting for CPU on a VM at 92-99 %, not query work. So the gain from a cache
is not a faster query but **no round trip at all** for most requests: no connection borrow, no JDBC, no Postgres CPU,
no Hibernate mapping. An index would not help the `count(*)` much (it has to visit every row) and nothing helps a
deep `OFFSET` short of keyset pagination, which changes the API.

## How it was reproduced
**Tests** (Testcontainers Postgres + Redis, SQL statements counted with Hibernate statistics, Kafka listener off so
nothing else runs queries while counting):
```
./mvnw -pl catalog-service -am verify -Dit.test=ProductCacheIT,ProductCacheRedisDownIT -Dtest=none -Dsurefire.failIfNoSpecifiedTests=false -Dfailsafe.failIfNoSpecifiedTests=false
```

Before the fix (2026-12-03, laptop i5-8265U, Docker/WSL2 3 GB):

| Test | Expected with a cache | Before the fix |
|---|---|---|
| Same list page read 50 × | ≤ 2 statements (one page + count, then hits) | **50 statements**, FAILED |
| 50 requests at the same moment on a page nobody loaded (stampede) | ≤ 2 statements (one load, the others wait for it) | **50 statements**, FAILED |
| Unknown product id read 20 × | ≤ 1 statement ("not found" cached) | **20 statements**, FAILED |
| Product detail read 20 × | ≤ 21 (product once, stock every time) | **40 statements**, FAILED |
| Guards: stock live after a reserve; update / create / deactivate visible on the next read | pass | pass (4 of 4) |
| Guard: Redis down → list + detail still 200, fast; readiness UP | pass | pass, 20-47 ms per list + detail pair |

The list tests show 1 statement per read, not 2: the test database holds fewer products than one page, and Spring
Data skips the `count(*)` when the first page is not full. On the VM (10 000+ products, random deep pages) every list
read runs both queries.

## Root cause
Data that changes a few times a day (admin edits) was read from Postgres on every request. 90 % of the baseline's
traffic was such reads, so catalog's 10 connections were spent re-computing the same pages: ~145-187 borrows a second,
each held ~44-50 ms on a CPU-bound VM, which fills the pool (Little's law: ~8 of 10 busy on average, every burst
queues). Incident 008 bounded the queue (2 s, then 503); the demand itself stayed.

## Fix
Decision [020](../decisions/020-product-cache.md), catalog-service:
1. `ProductCache` (cache-aside in Redis, `StringRedisTemplate`, JSON):
   - list pages under `catalog:products:v<version>:<page>:<size>:<sort>`; a create/update INCRs the version **after
     commit**, so the next read misses and loads fresh data;
   - product detail: product fields only under `catalog:product:<id>`, deleted after commit on update; **stock is
     always read live** (one primary-key lookup);
   - TTL 60 s ± 10 s jitter; unknown/inactive id cached as "not found" for 30 s;
   - single-flight per key (`ConcurrentHashMap<key, CompletableFuture>`): one load on a miss, the others wait;
   - fail open: Redis errors count as a miss, are counted and logged at most every 10 s; Redis timeouts 200 ms.
2. `ProductService` reads have no `@Transactional` any more: a transaction takes a connection when it begins, so a
   cache hit would still borrow one. Each repository call runs in its own read-only transaction, only on a miss.
3. Found by the guard test `PoolSaturationIT`: without the outer transaction, Hikari's timeout reaches the handler as
   `DataAccessResourceFailureException` (Spring Data's exception translation), not `CannotCreateTransactionException`,
   so a busy pool answered **500** instead of 503. `ApiExceptionHandler` now handles `DataAccessResourceFailureException`
   (parent of `CannotGetJdbcConnectionException`), still only when Hikari's timeout is in the cause chain.
4. Found by CI (the stampede test passed on the laptop, failed on the GitHub runner: **4 statements = 2 loads for 50
   requests**): a thread could miss in Redis just before the loader stored the value, and reach the single-flight map
   just after the loader had left it, so it became a second loader. Fix: the thread that becomes the loader looks in
   Redis once more before going to the database (double check). The loader stores in Redis before it leaves the map,
   so the late thread finds the value.
5. `application.yml`: Redis host/port, `catalog.cache.*`, `management.health.redis.enabled: false` (Redis down must
   not mark the catalog DOWN). `compose.yml`: `REDIS_HOST: redis`, `depends_on: redis: service_started`.
6. Metric `catalog_cache_requests_total{cache="list|product|write|evict", result="hit|miss|error"}`.

Edge cases left:
- An eviction that fails (Redis down at the moment of the change): stale list/detail for up to 70 s. Logged.
- Rows changed by SQL directly (`scripts/vm/loadtest-seed.sh`): visible after at most 70 s.
- Several catalog instances: single-flight is per instance (up to N loads per key); a Redis lock then.
- Redis down after it was up: Lettuce queues commands while reconnecting, so each request can wait the 200 ms
  timeout once (the list path skips the second call). Day 5 drill "stop Redis during load" measures it.

**Tests after the fix** (2026-12-03, laptop; full catalog module green, 32 IT):

| Test | Before | After |
|---|---|---|
| Same list page read 50 × | 50 statements | **1** |
| 50 requests at once on a cold page | 50 statements | **2** (one load: page + count) |
| Unknown product id read 20 × | 20 statements | **1** |
| Product detail read 20 × | 40 statements | **21** (product once, stock 20 ×) |
| Guards (live stock, update / create / deactivate visible) | pass | pass |
| Redis down: list + detail, readiness | 200, 20-47 ms per pair | 200, 17-38 ms per pair, readiness UP |
| `PoolSaturationIT` (incident 008 guard) | 503 | 500 on the first run (see Fix, point 3), then **503 in 2089 ms** |

## Before / after
_From real runs on one day (lesson from incident 008: single runs at the limit vary from day to day): `baseline.js`
200 RPS twice on the code before the fix, deploy, twice after. Per run: k6 summary, VM CPU (`vmstat`),
`pool-evidence.sh`, cache hit rate, Redis memory._

| Run | Before | After |
|---|---|---|
| `baseline.js` 200 RPS, run 1 | 2026-12-03 10:10Z, `00a4ac6`: 160.1 achieved, 13 837 dropped, p50/p95/p99 2075/4342/5801 ms, 0.77 % errors, FAILED, VM CPU 99 %; catalog 10 of 10 active, **189 pending, 396 timeouts**, wait max 2.09 s / avg 0.23 s, held avg 50 ms, 145 borrows/s, threads 222 | 2026-12-03 14:46Z, `493ff60`: 181.5 achieved, 7 112 dropped (400 VUs, cap reached), 638/3733/4998 ms, 0.00 % errors, FAILED, VM CPU 95 %; catalog max 8 of 10 active, 1 pending, 0 timeouts, wait max 0.29 s / avg 0.001 s, held avg 15 ms, 57 borrows/s, threads 135; cache hits list 93.5 % (43 553 / 3 047 misses), product 65.5 %; 3 Redis write errors (fail open); **warm-up**, see below |
| `baseline.js` 200 RPS, run 2 | 2026-12-03 10:22Z, `00a4ac6`: 198.7 achieved, 404 dropped, 87/1420/2495 ms, 1.24 % errors, FAILED, VM CPU 94 % | 2026-12-03 15:06Z, `493ff60`: **200.1 achieved, 0 dropped, 47/112/208 ms, 0.00 % errors, all thresholds passed, VM CPU 81 %**; catalog max 1 of 10 active, 0 pending, 0 timeouts, wait max 0.012 s, held avg 3.5 ms, 61 borrows/s, threads 56; cache hits list 94.4 % (50 922 / 3 010 misses), product 68.5 %, 0 Redis errors |
| `baseline.js` 200 RPS, run 3 | – | 2026-12-03 15:21Z, `493ff60`: **200.0 achieved, 0 dropped, 46/116/244 ms, 0.00 % errors, all thresholds passed, VM CPU 82 %** |
| Redis during the hold (run 3) | – | 1461 keys, used 3.04 MB (peak 3.14 MB) of 64 MB, 0 evicted keys: the rate limiter's keys are not pushed out |

Machine: Oracle A1 VM (2 OCPU, 12 GB), k6 on the laptop over the internet; VM CPU = `vmstat` average over the hold.

**Run 1 after the fix was warm-up, not the cache.** The containers started at 12:37Z and run 1 (14:40Z) was their
first load. In run 1 the cache missed as often as in run 2 (list 3047 vs 3010 misses) and catalog's pool never queued
(1 pending, 0 timeouts), yet every service was slower and used more CPU for fewer requests (gateway process CPU max
0.45 vs 0.31, catalog 0.36 vs 0.19, catalog connection held 15 vs 3.5 ms for the same queries). That
fits cold JVMs (code still interpreted, the JIT compiling it and using CPU); JIT activity itself was not measured.
Runs 2 and 3 on the same JVMs agree within 4 ms at p95. The before pair showed the same order (run 1 worse).
Lesson: one warm-up run after every deploy before a measured run (added to runbook 15, step 6).

**Result:** at 200 RPS, before vs after on the same day (warm runs): p95 1420 → **112-116 ms**, errors 1.24 % →
**0.00 %**, dropped 404 → **0**, VM CPU 94 → **81-82 %**. Catalog's pool went from the system's queue (189 waiting,
held 50 ms, ~7 of 10 connections busy on average) to ~0.2 busy (61 borrows/s × 3.5 ms). The ~60 borrows left are the
cache misses (pages expire every 60-70 s), the live stock reads and the order reserve calls.

**Next step up, 300 RPS** (2026-12-03 15:32Z, warm): 287.3 achieved, 3826 dropped, p50/p95/p99 649/1866/3234 ms,
0.00 % errors, FAILED, VM CPU 97 %. All request types slow down alike and nothing errors: the VM's 2 cores are full.
The full mix's breaking point moved from between 100 and 200 RPS (2026-11-30) to between 200 and 300.
