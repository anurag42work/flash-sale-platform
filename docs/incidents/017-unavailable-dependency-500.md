# Incident 017: an unavailable dependency answers 500 instead of 503

| | |
|---|---|
| Status | **Fixed and proven on the VM** (drills 4 and 5 rerun 2026-12-13, `60edf59`). Left open: a connection that breaks *during* a request still gives 500 (3 requests in drill 4; 502 → todo) |
| Services | gateway-service (downstream service unreachable), order / catalog / payment `ApiExceptionHandler` (database connection lost) |
| Found by | Failure drills 4 and 5 (step 5.2), [docs/failure-drills.md](../failure-drills.md) |
| Branch | found on `test/drill-results`; tests + fix on `incident/017-unavailable-503` |
| Related | incident 008 (pool timeout → 503 `SERVICE_BUSY` + `Retry-After`), Day 1 open issue "gateway returns 500 when a downstream service is down" |

## Symptom
A dependency that is temporarily gone is reported as **500 Internal Server Error** ("our bug") instead of **503
Service Unavailable** + `Retry-After` ("try again shortly"). A client, a retry policy or an alert can't tell a real
bug from a short outage; the 500 also counts as a server error in dashboards and SLOs.

**A. Gateway, order-service down** (drill 4: `docker kill` 06:27:03 UTC, healthy again 06:27:54, 100 RPS):
- Nginx: **443 × 500** in 11:57:0x-11:57:4x IST (= 06:27:0x-06:27:4x UTC), the only non-2xx answers; k6 orders 11.50 %
  errors, orders p95 **2040 ms**: each failed request waited the gateway's `connect-timeout: 2000` first.
- The gateway code has no handler for "downstream unreachable" (`ConnectException`, connect timeout), so Spring
  Cloud Gateway's default answers 500.

**B. Services, database connection lost** (drill 5: `docker compose restart postgres` 06:44:49 UTC, 100 RPS):
- 7 × "No database connection available" → 503 `SERVICE_BUSY` (incident 008: Hikari's timeout in the cause chain)
- **4 × "Unexpected error" log lines**: `JpaSystemException: Unable to rollback against JDBC Connection` (order, catalog,
  payment) and `JpaSystemException: JDBC exception executing SQL [select ... from products ...]` (catalog). Root
  causes in the logs:

  | Count | Root cause ("Caused by") |
  |---|---|
  | 3 | `java.sql.SQLException: Connection is closed` (a pooled connection broken by the restart) |
  | 1 | `org.postgresql.util.PSQLException: FATAL: terminating connection due to administrator command` (Postgres shutting down) |

- **Correction (2026-12-13, after the write-up): not all 4 were HTTP 500s.** `grep 'Unexpected error'` also matches
  Spring's scheduler message "Unexpected error occurred in scheduled task". payment-service has no HTTP error
  handler at all (its only endpoint is internal), so its line was the outbox relay's `@Scheduled` run (a query in a
  transaction), retried by the next poll. k6 saw **0 % errors on orders** and errors only on product reads, so
  order's line was most likely its relay too. **User-facing 500s: most likely catalog's 2** (product reads). Not
  provable now: the redeploy replaced the containers and their logs. k6's total (0.02 % of requests) fits 7 × 503 +
  2 × 500.
- Incident 008's handler maps to 503 only when `SQLTransientConnectionException` (Hikari: no connection within 2 s)
  is in the cause chain. A connection that **dies under a running request** is a different exception and falls
  through to the catch-all → 500.

## How it was reproduced
**On the VM:** runbook section 17, drills 4 and 5, with `baseline.js` at 100 RPS. Evidence commands: Nginx status
codes per 10 s for the drill window; `dc logs ... | grep -c 'No database connection available'` vs
`grep -c 'Unexpected error'`; the "Caused by" lines of the "Unexpected error" log entries.

**In tests (laptop, no VM):**
- `GatewayDownstreamUnavailableTest` (gateway, no Docker): catalog routed to a closed port (connection refused) and
  auth to `auth-service.invalid` (a name that never resolves, like a stopped container's name in Docker's DNS).
  Measured: both **HTTP 500**, Spring's default error body, no `Retry-After`.
- `DatabaseConnectionLostIT` (order-service, Testcontainers Postgres + the real Hikari pool) reads what a lost
  connection really looks like, instead of guessing:

  | Case | Measured exception | SQLState |
  |---|---|---|
  | pooled connection used after it was closed | `java.sql.SQLException: Connection is closed` | **none (null)** |
  | session killed (`pg_terminate_backend`) while idle, then used | laptop: `PSQLException: An I/O error occurred while sending to the backend.`; GitHub runner: `PSQLException: FATAL: terminating connection due to administrator command` | `08006` / `57P01` (timing: whether the driver reads the FATAL message before its send fails; the first CI run failed on a test that pinned 08006) |
  | session killed inside a transaction (the drill's case) | `JpaSystemException: Unable to rollback against JDBC Connection` → `TransactionException` → `SQLException: Connection is closed` | **none (null)** |

  The last row is drill 5's chain exactly: the query fails (08006), Hikari marks the connection broken, the rollback
  then fails on it, and **the rollback error replaces the first one** (not even kept as suppressed). So the SQLState
  alone can't recognise the most common case: Hikari's "Connection is closed" has none.
- `OrderControllerTest` / `ProductControllerTest`: the handler gets these chains (and the drill's 57P01 one). Today:
  **500**. A unique violation (23505) must stay 500 (guard).

## Root cause
"The dependency is temporarily unavailable" has several technical forms (connection refused, connect timeout, pool
timeout, connection closed, server shutting down). Only one of them (Hikari's pool timeout) was mapped to 503; the
gateway mapped none.

## Fix
Choices and alternatives: [decision 023](../decisions/023-unavailable-is-503.md).
- **Gateway** (`routing/DownstreamUnavailableHandler`): a `WebExceptionHandler` that runs before Spring Boot's default
  one. `ConnectException` (refused, and Netty's connect timeout, a subclass) or `UnknownHostException` in the cause
  chain → **503** ProblemDetail + `Retry-After: 5`, one warn log line with the route id. Everything else goes on to
  the default handler (504 on a response timeout, 500 otherwise).
- **Services** (`common-lib/.../db/DatabaseErrors`, used by the order and catalog `ApiExceptionHandler`): the
  catch-all checks the cause chain before deciding "bug → 500":
  - Hikari pool timeout → 503 `SERVICE_BUSY` (incident 008, unchanged behaviour; the two copies of that check are
    now one);
  - **connection lost** → 503 `SERVICE_UNAVAILABLE`, `Retry-After: 1`: an `SQLException` with SQLState class `08` or
    `57P01`-`57P03`, or Hikari's exact "Connection is closed" with no SQLState (what the drill's chain ends in, as
    measured). The text match is the only one without an SQLState; `DatabaseConnectionLostIT` pins the text.
- The plan said "by SQLState, not by message text"; the measurement showed the most common case has no SQLState,
  so the text rule was added for exactly that case.
- payment-service unchanged (decision 023: no user-facing HTTP; its drill-5 line was the scheduled relay).
- Not part of this fix: the gateway still waits up to the 2 s connect timeout per request on a stopped container;
  a shorter connect timeout or a circuit breaker per route would fail faster.

## Before / after
| | Before (2026-12-13, `cb2a57b`) | After |
|---|---|---|
| Tests: gateway, refused / unknown host | 500 / 500 | **503 / 503**, `Retry-After: 5`, ProblemDetail without internal addresses |
| Tests: order + catalog handler, connection lost (2 chains each) | 500 | **503** `SERVICE_UNAVAILABLE`, `Retry-After: 1` |
| Tests: unique violation (23505) | 500 | 500 (guard) |
| Drill 4: Nginx status codes while order-service is down (minute 20:45 IST) | 443 × **500** | **419 × 503, 0 × 500** (gateway log: 419 × "Service unreachable") |
| Drill 4: requests in flight at the SIGKILL (20:44:58 IST) | (inside the 443) | **3 × 500** (see below) |
| Drill 4: k6 orders | 11.50 % errors, p95 2040 ms | 10.82 % errors, p95 2039 ms (still failing while down: only the status changed) |
| Drill 5: HTTP 500 / 503 (Nginx, 20:58-20:59 IST) | most likely 2 / 7 | **0 / 21** (logs: 5 "Database connection lost" + 16 "No database connection available" = 21) |
| Drill 5: k6 | 0.02 % errors | 0.05 % errors, all thresholds passed |

**VM proof (2026-12-13, `60edf59`, 100 RPS, `baseline.js` with one drill product per drill):**
- Drill 4 (`docker kill` order-service 15:14:58Z, healthy again 15:15:47Z), product 430016:
  `sudo awk '$4 ~ /13\/Dec\/2026:20:45/ {print $9}' /var/log/nginx/access.log | sort | uniq -c` → 5413 × 200,
  184 × 202, **419 × 503**; `dc logs gateway-service | grep -c 'Service unreachable'` → **419**.
- Drill 5 (`docker compose restart postgres` 15:28:20Z), product 430018: Nginx 10 600 × 200, 1130 × 202,
  **21 × 503**, no 500; `grep 'Unexpected error' | grep -vc 'scheduled task'` → **0**.

**Still 500: a connection that breaks during a request.** The minute before the 419 × 503 had **3 × 500**, all
`POST /api/orders` at **20:44:58 IST = 15:14:58Z**, the second of the SIGKILL. The gateway logged 2 × `Connection
prematurely closed BEFORE response` and 1 × `Connection reset`: these requests had already reached order-service
when it died. That's not "can't reach" (`ConnectException`, which this fix maps to 503) and correctly not mapped to
503: the outcome is **unknown** (two of them had already claimed their Idempotency-Key, see failure-drills.md drill
4, and one unit of stock was reserved without an order). The fitting answer is **502 Bad Gateway**; the client then
looks up its order with the same Idempotency-Key. → todo.
