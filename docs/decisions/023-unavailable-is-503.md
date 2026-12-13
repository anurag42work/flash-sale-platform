# Decision 023: a temporarily unavailable dependency answers 503 + Retry-After, not 500

**Status:** accepted (incident 017, 2026-12-13) · **Scope:** gateway `DownstreamUnavailableHandler`, common-lib
`DatabaseErrors`, order + catalog `ApiExceptionHandler` · **Incident:** [017](../incidents/017-unavailable-dependency-500.md)

## Problem
Failure drills 4 and 5 showed two forms of "a dependency is briefly gone" answered as **500** ("our bug"):
the gateway when order-service was down, and the services when Postgres restarted under a running request.
A client, a retry policy or an alert can't tell a real bug from a short outage, and only 503 + `Retry-After` tells
the client "come back in a moment".

## Choices
| Choice | Why | Alternative → trade-off |
|---|---|---|
| Gateway: a `WebExceptionHandler` before Spring Boot's default one, mapping `ConnectException` (refused, connect timeout) and `UnknownHostException` in the cause chain to 503 ProblemDetail | ~40 lines, no new library; the status code is the bug, so fix the status code. Unknown host is included because Docker's DNS drops a stopped container's name: the same outage, another exception | **Spring Cloud CircuitBreaker per route** with a fallback → also stops the 2 s connect wait per request while a service is down (drill 4 p95 2040 ms), but a new library (not asked for) and per-route config. Kept as a later option |
| Gateway `Retry-After: 5` | A stopped service needs tens of seconds to come back (drill 4: ~51 s); 1 s would invite a retry storm against a dead service | 1 s like the services → faster recovery for a blip, more load during a real outage |
| Services: recognise a lost connection by the **root JDBC exception**: SQLState class `08`, `57P01`-`57P03`, or Hikari's exact "Connection is closed" (no SQLState) | Measured in `DatabaseConnectionLostIT`: the wrapper type depends on where it hits, and when the connection dies inside a transaction the rollback error **replaces** the first one, leaving only Hikari's "Connection is closed" without an SQLState | **By wrapper type** (`JpaSystemException`, `TransactionSystemException`) → a JpaSystemException can also be a real bug (a 500 must stay a 500). **By message text only** → fragile; used only for the one case without an SQLState, and pinned by the IT so an upgrade that changes it fails a test |
| One helper in common-lib (`DatabaseErrors`), used by order and catalog; checked in the catch-all handler | One rule, one unit test; the pool-timeout check (incident 008) was already copied in two handlers. The catch-all sees every wrapper type, so no list of exception types to keep in sync | Keep a copy in each service → three copies of a rule that must stay identical |
| Two codes: `SERVICE_BUSY` (pool timeout, 008) and `SERVICE_UNAVAILABLE` (connection lost, 017), both `Retry-After: 1` | Different causes for whoever reads the logs and dashboards; the same advice for the client | One code → simpler, but "overloaded" and "database restarting" look the same |
| payment-service unchanged | Its one HTTP endpoint is internal (order's reconciliation job, which retries); its drill-5 error was the `@Scheduled` outbox relay, retried by the next poll | Add the handler there too → consistent, but code for a case no user sees |

## Consequences
- **A lost connection during commit** has an unknown outcome; 503 tells the client to retry. Safe for orders: the
  retry carries the same Idempotency-Key and gets the stored 202 or creates the order once. The known gap stays
  (a key left `IN_PROGRESS` after a failure, docs/todo.md).
- 503s still count as 5xx in `HighErrorRate`: a long outage still alerts.
- The gateway still waits up to the 2 s connect timeout per request while a service is down; only the status
  changes.
