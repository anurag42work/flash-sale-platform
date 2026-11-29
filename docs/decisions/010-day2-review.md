# Decision 010: Fixes from the Day 2 review

**Status:** accepted (step 2.9) · **Services:** order-service, gateway-service, all consumers (common-lib)

The review found four things worth fixing now (the rest went to `docs/todo.md`). Three of them involve a real choice.

## 1. order-service's scheduled jobs: a pool of 3 threads (chosen)
**Problem (measured):** three `@Scheduled` jobs (outbox relay every 500 ms, reconciliation every 60 s, idempotency
cleanup hourly) shared Spring Boot's default scheduler of **1 thread**. `SchedulerIsolationIT`: during a reconciliation
run with a slow payment-service, a new order's event was published **10,248 ms** after it was written; with the fix,
**629 ms** (and 753 ms in the full suite run).

| Option | Pros | Cons |
|---|---|---|
| **`spring.task.scheduling.pool.size: 3` (chosen)** | One line; every job gets its own thread | Jobs still share one pool: a 4th job needs the size raised (comment in the yml) |
| A separate `TaskScheduler` per job | Full isolation, per-job naming | More code and config for 3 small jobs |
| Run the slow work `@Async` from the job | The scheduler thread returns at once | Overlapping runs become possible: the lock and bounded runs get harder to reason about |

A job never overlaps itself with `fixedDelay`: the next run is scheduled only after the previous one finished, also
with a bigger pool. payment-service has only one job, so it keeps the default.

## 2. Gateway route timeouts: connect 2 s, response 15 s (chosen)
**Problem (measured):** without a response timeout, a request to a hung service waited as long as the service hung:
`GatewayTimeoutTest` with a 5 s hang got **200 after 5,766 ms**. With a timeout (1 s in the test) it got **504 after
1,047 ms**.
- **Connect 2 s:** a healthy service accepts the TCP connection in milliseconds, so 2 s means it's down.
- **Response 15 s:** the slowest legit request is an order with many lines (one catalog reserve per line, each with a
  2 s read timeout). Shorter would cut off real orders. The client then retries with the same Idempotency-Key
  (incident 002).
- **Alternative:** per-route timeouts (route `metadata.response-timeout`): tighter for reads (e.g. 5 s for products).
  That's worth it once Day 4 load tests show real latencies.
- **Still open (todo, Day 3):** connection refused → 500 instead of a 503 ProblemDetail, and a circuit breaker per route.

## 3. Event versions: reject what the consumer doesn't know (chosen) vs a tolerant reader
`EventEnvelope.requireValid(type, supportedVersion)`: version < 1 or newer than the consumer supports →
`InvalidEventException` → straight to the DLT (incident 004), and replayable after the consumer is updated.
- **Why:** a producer deployed with a breaking change (version 2) before its consumers would otherwise be read with
  the version-1 schema. Jackson ignores unknown fields, and missing ones become null, so the damage would be silent.
  Parking it is visible and loses nothing.
- **Alternative: tolerant reader** (accept any version, read what you can). It works well for additive changes. It's
  dangerous when the meaning of a field changes. Our rule instead: an **additive change keeps the version number**
  (consumers ignore new fields), and a **breaking change bumps it**, with consumers updated first (they then accept
  1..2).
- Checked by `EventEnvelopeTest` and `PoisonMessageIT.eventWithAnUnsupportedVersionGoesStraightToTheDlt`.

## 4. README: the async flow as a Mermaid sequence diagram
GitHub renders Mermaid in Markdown, so the diagram lives next to the code and changes with it (no image to export).
