# Incident 008: connection pool exhaustion

| | |
|---|---|
| Status | Fixed in code (commit 2, 2026-12-02): tests green. VM before/after: to measure after the deploy |
| Service | order-service and catalog-service (HikariCP, 10 connections each) |
| Branch | `incident/008-pool-exhaustion` |
| Tests | `order-service/.../RemoteCallOutsideTransactionIT.java` (guard), `order-service/.../PoolSaturationIT.java`, `catalog-service/.../PoolSaturationIT.java`, `common-lib/.../KafkaErrorHandlingTest.java` |
| Decision | [019](../decisions/019-connection-pool.md) |
| VM evidence | `scripts/vm/pool-evidence.sh <start> <end>` (Prometheus, read-only) |
| Load test | `loadtest/order-list.js` 300 RPS, `loadtest/baseline.js` 200 RPS (same scripts as before) |

## Symptom
- 4.3 baseline, 200 RPS (2026-11-30): catalog-service had all 10 connections in use, **up to 190 threads waiting for
  one, for up to 7.2 s**. The run failed (p95 3302 ms).
- Incident 007's after-run, order list at 300 RPS (2026-12-01): order-service had all 10 connections in use, up to 50
  threads waiting, wait up to 1.0 s. The run failed (p95 1030 ms, VM CPU 89 %).

The usual suspect in a pool-exhaustion incident is a **long transaction**: a connection held while the thread waits
on something else (an HTTP call, a slow provider). The question is whether that is happening here.

## How it was reproduced / checked
1. **VM evidence**: `scripts/vm/pool-evidence.sh` runs `promtool query instant` inside the Prometheus container for
   the window of a load test: pool size, active and pending maximum, timeouts, wait time (acquire), **time a
   connection was held per borrow (usage)**, borrows per second, process CPU, threads, request rate.
   ```
   ROOT=/opt/flashsale/src bash ~/pool-evidence.sh 2026-12-01T19:34:50Z 2026-12-01T19:38:52Z
   ```
   Windows from the k6 result files (`finishedAt` minus the run's duration).
2. **Guard test** `RemoteCallOutsideTransactionIT`: pool of 2, a borrower waits at most 500 ms, the fake catalog
   answers after 1 s, 10 orders at once. Proves no connection is held during the catalog call.
3. **Failing test** `PoolSaturationIT` (order + catalog): the test borrows every connection of a pool of 2 and keeps
   them, then lists orders / products. Expects 503 ProblemDetail with `Retry-After: 1` in under 3 s.
   ```
   ./mvnw -pl order-service -am verify -Dit.test=PoolSaturationIT,RemoteCallOutsideTransactionIT -Dtest=none -Dsurefire.failIfNoSpecifiedTests=false -Dfailsafe.failIfNoSpecifiedTests=false
   ./mvnw -pl catalog-service -am verify -Dit.test=PoolSaturationIT -Dtest=none -Dsurefire.failIfNoSpecifiedTests=false -Dfailsafe.failIfNoSpecifiedTests=false
   ```

## Evidence
**VM, Prometheus** (Oracle A1, 2 OCPU / 12 GB; read 2026-12-02 for both windows):

| | Order list 300 RPS (12-01 19:34:50-19:38:52 UTC) | Baseline 200 RPS (11-30 20:14:20-20:20:23 UTC) |
|---|---|---|
| Pool that queued | order: 10 of 10 active, **50 pending** (catalog idle) | catalog: 10 of 10 active, **190 pending** (order max 4 active) |
| Wait for a connection | max 0.999 s, avg 0.017 s | **max 7.212 s, avg 0.435 s** |
| Held per borrow (usage) | **max 0.172 s, avg 0.012 s** | **max 0.827 s, avg 0.046 s** |
| Borrows per second | 268.0 | 170.7 |
| Timeouts (30 s default) | 0 | 0 |
| Process CPU max (of the container's CPUs) | order 0.34 | catalog 0.21, order 0.18 |
| Live threads max | order 180 | catalog 223 (Tomcat: 200 request threads) |

**Reading:**
1. **No long transactions.** A connection is held for milliseconds on average and never more than 0.83 s. An HTTP
   call inside a transaction would show hold times of seconds that follow the downstream latency. Code check matches:
   `OrderService.create` calls catalog before its `TransactionTemplate`, `IdempotencyService` has no
   `@Transactional`, `open-in-view` is off in both services.
2. **The pool runs out on demand.** Little's law: busy connections = borrows/s × hold time. Catalog: 170.7 × 0.046 ≈
   **7.8 of 10 busy on average**, so every burst fills the pool. Order at 300 RPS: 268 × 0.012 ≈ 3.1 on average, but
   bursts still reach 10 active and 50 pending. Catalog's 46 ms per borrow is the product list itself (deep offset
   page + `count(*)` on every request): query cost, handled by incident 009 (cache), not by the pool.
3. **The real defect: waiting has no useful limit.** Hikari's default `connection-timeout` is 30 s, Tomcat has 200
   threads, so up to 190 requests queue for 10 connections and wait seconds. Nothing sheds load early, and a request
   that does reach 30 s gets the catch-all **500**, not a 503 a client could retry.

**Tests, before the fix** (2026-12-02, laptop i5-8265U, Docker/WSL2 3 GB):
- `RemoteCallOutsideTransactionIT` **passes**: `10 orders, catalog 1000 ms, pool 2 / wait 500 ms -> 10 accepted in
  1481 ms` (1976 ms on the first run).
- **Mutation** (`@Transactional` on `OrderService.create`, catalog call inside the transaction, reverted): **2 of 10
  accepted, 8 × 500** in 2403 ms, log `Connection is not available, request timed out after 500ms`. The guard
  catches a remote call moved into a transaction.
- `PoolSaturationIT` **fails in both services**: `No answer within PT6S: the request is still queued for a database
  connection` (the client gives up at 6 s; the server would wait 30 s and then answer 500).

Side finding: the test's `FakeCatalog` reserved with `get` + `put` (not atomic). Ten concurrent reserves left stock 3
instead of 0 although all 10 orders were accepted. Fixed in the fake (check + decrement under one lock); the real
catalog uses a conditional `UPDATE` (incident 001).

## Root cause
Not a long transaction: the pools ran out on **demand** (catalog: ~8 of 10 connections busy on average from its
slow product-list query; order: bursts at 300 RPS). What made it an incident is the **unbounded wait**: Hikari's
default `connection-timeout` of 30 s let up to 190 of Tomcat's 200 threads queue behind 10 connections for seconds,
nothing shed load early, and a request that did time out got the catch-all 500 instead of a retryable 503.

## Fix
Decision [019](../decisions/019-connection-pool.md), order-service + catalog-service:
1. `spring.datasource.hikari.connection-timeout: ${DB_CONNECTION_TIMEOUT_MS:2000}`: wait at most 2 s for a connection.
2. `ApiExceptionHandler`: `CannotCreateTransactionException` (JPA) / `CannotGetJdbcConnectionException` (JdbcClient)
   with `SQLTransientConnectionException` in the cause chain → **503 ProblemDetail, `Retry-After: 1`,
   `code: SERVICE_BUSY`**, one warning log line. Other causes stay 500.
3. `leak-detection-threshold: ${DB_LEAK_DETECTION_MS:10000}`: a connection held > 10 s is logged with the stack
   trace of the code that borrowed it (a long transaction would show up there).
4. Pool size stays 10 (Postgres shares the 2 cores; more connections would mostly add contention).
5. common-lib `KafkaErrorHandling`: a listener that fails on a busy pool is retried every 2 s for up to 5 minutes
   before the DLT (was: 3 attempts, ~9 s with the new 2 s timeout). Found while making the fix: without it, the 2 s
   timeout would send stock releases and payment results to the DLT under the same load.

Edge cases left (they existed with the 30 s timeout too; 2 s makes them more likely under overload, todo Medium):
- Order creation's transaction fails on a busy pool *after* catalog reserved the stock: the reservations are released
  (best effort, as before) and the idempotency key is deleted so the client can retry. If that delete also finds no
  connection, the key stays `IN_PROGRESS` until the cleanup job removes it (24 h TTL); a retry with the same key gets
  409 `IDEMPOTENCY_KEY_IN_PROGRESS`.
- The order commits, then `complete()` (store the response for the key) finds no connection: the client gets 503
  although the order exists and goes on through the saga. A retry with the same key gets 409 (no duplicate order,
  which is the important part), but never the stored 202.

**Tests after the fix** (2026-12-02, laptop):
- `PoolSaturationIT` order: **503 in 2305 ms**, `Retry-After: 1`, body `{"status":503,"detail":"The service is busy,
  try again shortly","code":"SERVICE_BUSY",...}`. Catalog: **503 in 2537 ms**, same body. Before: no answer within
  6 s (the server would have waited 30 s, then 500). The limit in the test is 4 s (2 s wait + margin for a cold
  first request).
- `RemoteCallOutsideTransactionIT`: still 10 of 10 accepted (1685 ms).
- `KafkaErrorHandlingTest`: busy pool → 150 retries × 2 s = 5 min; other failures → default back-off (null).

## Before / after
_To fill from the real runs after the deploy: same k6 scripts, `pool-evidence.sh` for each window, VM CPU from vmstat._

| Run | Before | After |
|---|---|---|
| `order-list.js` 300 RPS | 299.6 achieved, p95 1030 ms, FAILED, VM CPU 89 %; order pending max 50, wait max 1.0 s | |
| `baseline.js` 200 RPS | 185.2 achieved, p95 3302 ms, 0.32 % errors, FAILED, VM CPU 98 %; catalog pending max 190, wait max 7.2 s | |
