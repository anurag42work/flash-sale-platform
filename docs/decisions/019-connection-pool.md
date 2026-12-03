# Decision 019: connection pool limits and "database busy" handling (incident 008)

**Status:** accepted (step 4.4, 2026-12-02) · **Scope:** `order-service` + `catalog-service` `application.yml`
(Hikari), their `ApiExceptionHandler`, `common-lib` `KafkaErrorHandling`, `PoolSaturationIT` (order + catalog),
`RemoteCallOutsideTransactionIT`, `KafkaErrorHandlingTest`, `scripts/vm/pool-evidence.sh`

## Problem
Under load the 10-connection pools filled up: catalog had 190 threads waiting for up to 7.2 s (4.3 baseline, 200 RPS),
order 50 threads for up to 1.0 s (order list, 300 RPS). Connections were held for milliseconds (avg 12-46 ms, max
0.83 s): no long transactions, the pools ran out on demand. The defect is the waiting itself: Hikari's default
`connection-timeout` is 30 s, Tomcat has 200 threads, and a request that does time out gets the catch-all 500.

## Choices
| Choice | Why | Alternative → trade-off |
|---|---|---|
| Keep `maximum-pool-size` 10 | Postgres runs on the same 2 OCPU VM (cap 1.5 CPUs); the HikariCP rule of thumb (cores × 2 + spindles ≈ 5 per DB server) says more connections mostly add contention. Catalog's 46 ms per borrow is its slow list query (deep `OFFSET` + `count(*)`), which a bigger pool only runs more of at once | Pool 30 → absorbs bursts, but moves the queue into Postgres, costs memory per connection, and 4 services × 30 = 120 > our Postgres `max_connections=100` (`compose.yml`) |
| `connection-timeout` 2 s (`DB_CONNECTION_TIMEOUT_MS`) | A request either gets a connection soon or is turned away; 2 s is well inside the gateway's 15 s response timeout and a user's patience | Shorter (250-500 ms) → sheds load sooner but turns short bursts into errors; longer (5-10 s) → fewer errors, but threads and memory pile up again |
| 503 ProblemDetail + `Retry-After: 1`, `code: SERVICE_BUSY` | Tells the client "temporary, try again" (RFC 9110); detected by `SQLTransientConnectionException` in the cause chain of `CannotCreateTransactionException` (JPA) / `CannotGetJdbcConnectionException` (JdbcClient). Other causes stay 500 | Leave the 500 → the client can't tell overload from a bug, and the alert/SLO counts it as an error of ours either way |
| `leak-detection-threshold` 10 s (`DB_LEAK_DETECTION_MS`) | Logs a warning with the borrower's stack trace if a connection is held longer than 10 s: a long transaction shows up in the logs with its code location | No detection → only the usage metric shows it, without the code location. Cost: a timer per borrow. Measured 2026-12-03 (same-day A/B, order list): 200 RPS 69 ms / 69 % CPU with it vs 68 ms / 68 % for the code before 008; 300 RPS 1582 ms / 94 % with it vs 1372 ms / 92 % without it, one run each, inside the run-to-run spread at saturation. No cost shown, so it stays on; `DB_LEAK_DETECTION_MS=0` turns it off if a future measurement shows one |
| Kafka listeners: "database busy" retried every 2 s for up to 5 min, then the DLT (`KafkaErrorHandling.backOffFor`) | With 2 s timeouts a listener on a full pool would reach the DLT after ~9 s (3 attempts), although the record is fine. Retrying keeps stock releases and payment results flowing without manual replays; the partition waits, so events stay in order | Separate pool for listeners and jobs → full isolation, but more config and more connections to Postgres. Accept the DLT → no code, but manual `dlt.sh` replays after every overload |
| No new env vars in `.env.example` / `compose.yml` | Tuning knobs with defaults in `application.yml`, same as `DB_POOL_SIZE`; to override on the VM, add them to the service's `environment` in `compose.yml` | Wire them all through `.env` → more places to keep in sync for values that rarely change |
| Guard test instead of a code rule | `RemoteCallOutsideTransactionIT` fails if a catalog call moves into the transaction (mutation: 2 of 10 orders accepted, 8 × 500) | ArchUnit-style rule → catches more patterns, but a new library and harder to explain |

## Not changed
- payment-service pool: no user-facing HTTP endpoints under load; its listener already gets the busy-DB retry from
  `common-lib`.
- `OutboxRelay` holds 1 connection (and row locks) while waiting for Kafka acks: bounded by the send timeout and
  one relay run at a time, so at most 1 connection.
- Tomcat `threads.max` (200): fewer threads would queue in the accept queue instead of the pool; with a 2 s pool limit
  the wait is bounded already.

## Consequences
- Overload now shows as 503s (k6 `http_req_failed` counts them) instead of multi-second latency. A run can "fail" on
  errors where it failed on p95 before: compare both.
- A busy database delays a Kafka partition by up to 5 minutes before the DLT; the consumer lag alert shows it.
- Catalog's slow product list remains: incident 009 (cache) is the fix for the demand itself.
- Measured after the deploy (incident 008 "Before / after", 2026-12-02/03): the wait for a connection dropped from up to
  7.2 s to at most ~2.7 s, every overload error was a 503 (0 × 500), and at 200 RPS on the order list the fix costs
  no measurable CPU. The 300 RPS order list fails with and without the fix (VM CPU 91-94 %).
