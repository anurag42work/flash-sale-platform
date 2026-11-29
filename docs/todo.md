# Todo

Open items from reviews, by severity. Each one says where it's planned. Fixed items are removed (git history keeps them).
Source: Day 1 review (step 1.8, 2026-11-23) unless noted.

## High

- [ ] **Reserved stock can still leak.** Incident 003 (step 2.2) fixed the lost event, and a failed order
  transaction now releases its reservations. Still open: catalog times out *after* reserving, or order-service
  crashes between reserve and commit, so the stock stays reserved with no order. The reconciliation job (2.6) can't
  see these (there is no order row). Fix: reservations with a TTL in catalog (reserved_until + a sweeper), confirmed
  by the order. → Continuation plan.
- [ ] **A payment timeout is not proof that nobody was charged** (source: step 2.5). Payments FAILED with
  `PROVIDER_UNAVAILABLE` may have been charged by a real provider after we gave up. Needs a reconciliation job that
  asks the provider for the final status (refund or confirm) and/or provider webhooks. The 2.6 job only asks
  payment-service, not the provider. → Continuation plan.
- [ ] **Charge in flight while the order expires** (source: step 2.6). payment-service writes the payment row only after
  the provider answers, so `expire` can win while a charge is running: customer charged, order FAILED. Fix: insert a
  PROCESSING payment row before charging; `expire` then reports "in progress" and the job waits. → Continuation plan.
- [ ] **Outbox head-of-line blocking.** The relay stops at the first failed row (to keep order). A row that can
  never be published (e.g. payload over `max.request.size`) blocks all later events. Add max attempts + a
  "parked" state, an alert on `attempts`, or skip rows of other aggregates. Not covered by 2.4 (consumers) or 2.6
  (the job settles the stuck orders, but the relay stays blocked). → Day 4 (alert) / continuation plan.
- [ ] **Credential stuffing over many IPs** (source: step 2.7). The login limit is per IP (5/min), so a botnet stays under
  it. Add a per-account limit (key = email from the body) and/or lockout with growing delays in auth-service. → Continuation plan.

## Medium

- [ ] **Gateway returns 500 when a downstream service is down** (connection refused) and has no circuit breaker.
  Timeouts are done (2.9: connect 2 s, response 15 s → 504). Still: map refused connections to a 503 ProblemDetail and add
  Spring Cloud CircuitBreaker per route. → Day 3.
- [ ] **Start every built image once in CI** (source: step 2.8). Tests run on a full JDK; the runtime image is a JRE with fewer
  modules (`jdk.random` missing crashed payment-service on the VM). A CI job that starts each image and waits for
  readiness catches this before deploy. Since step 3.1 the image has its own `HEALTHCHECK`, so CI can `docker run` it and
  wait for `healthy`. Step 3.2: the `stack` job in ci.yml does this (remove after its first green run on a PR). → Day 3 (step 3.2).
- [ ] **Rate limiter running open unnoticed** (source: step 2.7). With Redis down, limits are off (fail open, by design).
  Alert on Redis being unreachable / limiter errors. → Day 4 (step 4.1).
- [ ] **No alert when messages land on a DLT** (source: step 2.4). Add a metric (DLT end offsets or a counter in
  the recoverer) and a Grafana alert. → Day 4 (step 4.1).

## Low

- [ ] **Fresh Kafka volume with auto-create off: not yet tested** (source: step 3.1). Consumers subscribe to topics that
  another service creates (e.g. payment listens to `order.created`, created by order-service). Expected: `UNKNOWN_TOPIC_OR_PARTITION`
  warnings until the producer starts, then partitions assigned. Verify once on the VM (`dc down` + remove only `kafkadata`, or a
  scratch compose project) with `kafka-consumer-groups.sh --describe --all-groups`. If a consumer stays unassigned: each service
  also declares the topics it consumes. Step 3.2: `stack.sh kafka-check` in CI checks it on every run (remove after the first green run).
- [ ] **Sent outbox rows and `processed_events` are never deleted** (source: steps 2.2, 2.3, Day 2 review). One daily cleanup per
  service: `DELETE FROM outbox WHERE sent_at < now() - 7 days` and `DELETE FROM processed_events WHERE processed_at < now() - 7 days`.
  7 days must stay longer than any redelivery (DLT replays included), or a late duplicate is processed again. → Day 4 tuning.
- [ ] **Order creation reserves stock one item at a time over HTTP** (source: Day 2 review). Latency grows with the number of
  lines (each up to the 2 s read timeout). Options: one batch reserve endpoint, or parallel calls. → Day 4 (measure first).
- [ ] **The correlation id stops at Kafka** (source: Day 2 review). Logs can't follow one order from the gateway through payment
  and catalog. Put it (or a trace id) in a Kafka header and the MDC of each listener. → Day 4 (step 4.2, tracing).
- [ ] **Order total can overflow `numeric(12,2)`**: price allows 10 integer digits, × quantity 100 × 50 lines.
  The save fails with a 500 *after* stock was reserved (since 2.2 the reservations are released, but the user gets a 500).
  Fix: cap the order total (or the price) and reject with 422 before reserving.
- [ ] **Expired/revoked refresh tokens are never deleted.** Add a scheduled cleanup (like the idempotency one)
  and an index on `expires_at`.
- [ ] **Idempotency key stuck IN_PROGRESS after a crash** → 409 until the hourly cleanup (up to about 25h).
  Possible: treat IN_PROGRESS older than a few minutes as abandoned. (From step 1.7.)
- [ ] **Product sort by name/price has no index** (full sort). Fine at 10k rows; measure on Day 4.
- [ ] **No `aud` (audience) claim in the JWT.** Only one audience exists today; add it if more clients/APIs appear.
- [ ] **A request with an invalid token on a public route gets 401** (the resource server checks any bearer token).
  Standard behaviour; revisit only if clients complain.

## Deliberate (kept for incident demos)

- [ ] Order list loads items lazily per order (N+1). → Incident 006, Day 4.
- [ ] No index on `orders (user_id, created_at)`. → Incident 007, Day 4.
