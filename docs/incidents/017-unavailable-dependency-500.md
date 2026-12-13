# Incident 017: an unavailable dependency answers 500 instead of 503

| | |
|---|---|
| Status | **Reproduced on the VM (2026-12-13), not fixed.** Two places, same mistake. Fix to plan with the user |
| Services | gateway-service (downstream service unreachable), order / catalog / payment `ApiExceptionHandler` (database connection lost) |
| Found by | Failure drills 4 and 5 (step 5.2), [docs/failure-drills.md](../failure-drills.md) |
| Branch | found on `test/drill-results` (recorded only; no code change) |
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
- **4 × "Unexpected error" → 500**: `JpaSystemException: Unable to rollback against JDBC Connection` (order, catalog,
  payment) and `JpaSystemException: JDBC exception executing SQL [select ... from products ...]` (catalog). Root
  causes in the logs:

  | Count | Root cause ("Caused by") |
  |---|---|
  | 3 | `java.sql.SQLException: Connection is closed` (a pooled connection broken by the restart) |
  | 1 | `org.postgresql.util.PSQLException: FATAL: terminating connection due to administrator command` (Postgres shutting down) |

- Incident 008's handler maps to 503 only when `SQLTransientConnectionException` (Hikari: no connection within 2 s)
  is in the cause chain. A connection that **dies under a running request** is a different exception and falls
  through to the catch-all → 500.

## How it was reproduced
Runbook section 17, drills 4 and 5, with `baseline.js` at 100 RPS. Evidence commands: Nginx status codes per 10 s for
the drill window; `dc logs ... | grep -c 'No database connection available'` vs `grep -c 'Unexpected error'`; the
"Caused by" lines of the "Unexpected error" log entries.

## Root cause
"The dependency is temporarily unavailable" has several technical forms (connection refused, connect timeout, pool
timeout, connection closed, server shutting down). Only one of them (Hikari's pool timeout) was mapped to 503; the
gateway mapped none.

## Fix (not done; to plan with the user, test first)
- **Gateway**: a handler for connection failures to a route's service (connect refused / connect timeout) → 503
  ProblemDetail + `Retry-After`. Failing test first: a route to a closed port → today 500, then 503.
- **Services**: extend incident 008's cause-chain check: besides Hikari's timeout, treat a lost connection as 503,
  recognised by the JDBC SQLState of the root cause (class `08` = connection exception; `57P01` = admin shutdown)
  rather than by message text. The exact SQLState of `Connection is closed` is to be read in the test, not assumed.
  Failing test first: close the pooled connections under a request (or terminate the backend) → today 500, then 503.
- Also worth a look (not part of this fix): the gateway waited 2 s per request on a stopped container; a shorter
  connect timeout fails faster but risks false failures on a slow VM.

## Before / after
| | Before (2026-12-13, `cb2a57b`) | After |
|---|---|---|
| Drill 4: status of orders while order-service is down | 443 × **500** | |
| Drill 5: requests answered 500 / 503 | **4** / 7 | |
