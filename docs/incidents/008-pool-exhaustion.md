# Incident 008: connection pool exhaustion

| | |
|---|---|
| Status | Fixed (PR #35, deployed 2026-12-02 as `6eb4c79`). VM after-runs 2026-12-02 + same-day A/B check 2026-12-03: done |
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
Same k6 scripts, `pool-evidence.sh` for each window, VM CPU from `vmstat` (runbook 15). VM Oracle A1 2 OCPU / 12 GB,
load from the laptop (i5-8265U, Docker closed). All result files in `loadtest/results/`, every row in
[performance.md](../performance.md).

| Run | Before | After (`6eb4c79`) |
|---|---|---|
| `baseline.js` 200 RPS | 2026-11-30: 185.2 achieved, p95 3302 ms, 0.32 % errors, FAILED, VM CPU 98 %; catalog pending max 190, **wait max 7.2 s, 0 timeouts (30 s limit)** | 2026-12-02 run 1: 191.3 achieved, p95 2977 ms, **6.71 % errors**, FAILED, CPU not measured; catalog pending 191, **wait max 2.69 s, 4138 timeouts**. Run 2: 199.6, p95 718 ms, 0.46 % errors, FAILED, CPU 92 %; wait max 2.31 s, 310 timeouts |
| `order-list.js` 200 RPS | 2026-12-03 rollback to `a3a55fb`: 200.1, p95 68 ms, 0 %, CPU 68 %; pending 0, held avg 2.8 ms | 2026-12-03: 200.1, p95 69 ms, 0 %, **CPU 69 %**. 2026-12-02: p95 76 ms, CPU 76 % |
| `order-list.js` 300 RPS | 2026-12-01: 299.6, p95 1030 ms, FAILED, CPU 89 %. 2026-12-03 rollback: 301.2, p95 1276 ms, FAILED, CPU 91 %; pending 46, **wait max 2.83 s**, 0 timeouts | 2026-12-03: 294.1, p95 1582 ms, 0.14 % errors, FAILED, CPU 94 %; pending 78, **wait max 2.13 s, 89 timeouts (= the errors)**. 2026-12-02: p95 2437-2514 ms, CPU 96-97 % |

**What changed, and what did not:**
1. **The wait is bounded.** Before: up to 7.2 s in a queue (and up to 30 s allowed). After: max 2.1-2.7 s, which is
   the 2 s limit plus the time to finish the request. That is the fix doing its job.
2. **Overload is now an error, not a long wait.** Baseline run 1: catalog 503 × 3914 + order 503 × 632 = gateway
   503 × 4431, **0 × 500**, 4063 `No database connection available` log lines. Order list 300 RPS: 89 pool timeouts
   ≈ the 0.14 % errors k6 counted (about 87 of ~62 000). Every error was a fast, retryable 503 `SERVICE_BUSY`.
3. **The demand did not change**, so neither baseline run passes: catalog's product list still needs ~8 of its
   10 connections at 200 RPS. That is incident 009 (cache), as expected in the root cause.
4. **The baseline after-runs vary a lot** (6.71 % vs 0.46 % errors, held avg 44 vs 23 ms for the same load, 11 minutes
   apart, reason not found). Single runs at saturation are noisy; see the A/B check below.

## A/B check: does the fix cost CPU? (2026-12-03)
The 12-02 order-list run at 300 RPS was much worse than on 12-01 (p95 2437-2514 ms at 96-97 % CPU vs 1030 ms at
89 %). A warm repeat on 12-02 gave the same, so it was not a cold start. Instead of guessing, the same pair of runs
(200 RPS as warm-up, then 300 RPS) was repeated on one morning with three versions of the code, nothing else changed:

| Code (2026-12-03) | 200 RPS p95 / VM CPU | 300 RPS achieved, p95 / VM CPU | 300 RPS dropped, errors | 300 RPS order pool: pending max, wait max, held avg, timeouts |
|---|---|---|---|---|
| `a3a55fb` (before 008, `rollback.sh`) | 68 ms / 68 % | 301.2, **1276 ms / 91 %** | 372, 0 % | 46, 2.83 s, 14.8 ms, 0 |
| `6eb4c79` with leak detection off (`DB_LEAK_DETECTION_MS=0`, temporary compose override) | 197 ms / 74 % (cold: containers had just been recreated) | 296.0, **1372 ms / 92 %** | 737, 0 % | 31, 1.10 s, 13.7 ms, 0 |
| `6eb4c79` as deployed (leak detection 10 s) | 69 ms / 69 % | 294.1, **1582 ms / 94 %** | 1082, 0.14 % | 78, 2.13 s, 17.5 ms, 89 |

**Reading:**
- At **200 RPS** the fix costs nothing measurable: 69 ms / 69 % vs 68 ms / 68 %.
- At **300 RPS every version fails**, at 91-94 % VM CPU. Even the old code had all 10 connections busy and 46 threads
  waiting, and a connection was held 5× longer than at 200 RPS (14.8 vs 2.8 ms) for the same queries: the CPU is
  full, so everything takes longer, and the pool is where the queue becomes visible. **300 RPS is the CPU limit of
  this VM for the order list**, whatever the code.
- Yesterday's 2.4 s was mostly the VM, not the code: the same `6eb4c79` gave 1582 ms today. Oracle's A1 shapes run
  on shared hardware; how much it varies from day to day is not measured here.
- Leak detection off vs on: 1372 vs 1582 ms and 92 vs 94 % CPU, one run each. That is inside the spread of single
  runs at saturation (see point 4 above), so **no cost could be shown**. It stays on (decision 019).
- The 08:06 UTC run (rollback, first run on cold containers, p95 262 ms, no CPU reading) is a warm-up and is not
  compared.
