# Failure drills (step 5.2)

Break one dependency at a time on the live VM, under load, and check what users and the data see. How to run them:
[runbook section 17](deploy/oracle-vm.md#17-failure-drills-step-52). Design: [decision 022](decisions/022-failure-drills.md).

Every drill runs with the same load and the same checks:
- **Load:** `loadtest/baseline.js` at 100 RPS (80 % product list, 10 % detail, 10 % orders), with
  `-e ORDER_PRODUCT_ID=<id>`: every order buys one drill product (`FLASH-`, 100 000 units, a new one per drill).
  100 RPS passed with room to spare on Day 4, so errors come from the drill, not from CPU.
- **During:** the drill script prints one line every 5 s (UTC time, seconds since start, container states, unsent
  outbox rows and the age of the oldest, PENDING orders, idempotency keys stuck IN_PROGRESS), undoes the action
  (also on Ctrl+C), and waits for **recovery** = every container healthy and no outbox row unsent for > 10 s.
- **After:** the orders created during the drill by status and reason (printed by the script), and one minute later
  `STOCK=100000 bash scripts/vm/verify-invariants.sh` (stock conserved, no duplicate buyer, no stuck key, outbox
  drained, Kafka lag 0, DLT counts).

"Expected" is what the design says should happen. "Observed" is filled in only from a real run, with its output.

---

## Drill 1: Redis stopped (60 s)
**Command (VM):** `bash /opt/flashsale/src/scripts/drills/01-redis-stop.sh`

**Expected:**
- Gateway rate limiter fails open (decision 008): requests keep passing; gateway logs "can't reach Redis" warnings.
- Catalog product cache fails open (decision 020): every read is a miss and goes to Postgres; no user errors from
  Redis itself. Catalog's pool works harder (as before incident 009: at 100 RPS that passed on 2026-11-30).
- After the start: the cache fills again within a TTL (60-70 s).

**Watch in Grafana:** dashboard 2 (catalog Hikari active/pending), Prometheus
`sum by (cache, result) (rate(catalog_cache_requests_total[1m]))` (result="error" during the outage), dashboard 1
(error rate, p95).

**Observed:** _(from the run)_

**Fix:** _(if needed)_

---

## Drill 2: Kafka stopped (120 s)
**Command (VM):** `bash /opt/flashsale/src/scripts/drills/02-kafka-stop.sh`

**Expected:**
- Order creation keeps answering 202: the order and its outbox row commit in one database transaction (incident 003);
  Kafka is not on the request path.
- "order outbox unsent" grows (~10 orders/s at this load), the oldest row ages; the relay logs "not published yet,
  will retry".
- No payments, so orders stay PENDING during the outage.
- After the start: the outbox drains, payments run, orders become CONFIRMED/FAILED; DLT counts unchanged (nothing
  was consumed, so nothing could fail).

**Watch in Grafana:** dashboard 3 (outbox_pending order + payment, consumer lag), dashboard 1 (orders p95: should not
move much).

**Observed:** _(from the run)_

**Fix:** _(if needed)_

---

## Drill 3: payment provider slow (5000 ms for 120 s)
**Command (VM):** `bash /opt/flashsale/src/scripts/drills/03-payment-slow.sh`

**Expected** (incident 005, decision 006):
- Each provider call is cut by the TimeLimiter after 2 s; the circuit breaker opens after >= 10 calls with >= 50 %
  failures; while open, calls fail fast; every 10 s it tries again (half-open).
- Orders end FAILED with reason `PAYMENT_PROVIDER_UNAVAILABLE`; their stock is released (the stock check passes).
- Order creation itself (202) is not affected: payment is asynchronous.
- Alert `CircuitBreakerOpen` (rule `for: 1m`): open question for this drill. The breaker goes half-open every 10 s;
  if the rule's condition is false during half-open, the 1-minute timer restarts and the alert may never fire while
  the provider is slow. Check the Prometheus alerts page: firing, pending, or nothing.
- Note: recreating payment-service takes it down for its start time at the beginning and the end; its Kafka consumer
  then catches up. That is not the drill; the slow window is.

**Watch in Grafana:** dashboard 4 (Resilience4j: breaker state, calls by outcome), dashboard 5 (orders failed by
reason), Prometheus alerts page.

**Observed:** _(from the run)_

**Fix:** _(if needed)_

---

## Drill 4: order-service killed (down 20 s)
**Command (VM):** `bash /opt/flashsale/src/scripts/drills/04-kill-order-service.sh`

**Expected:**
- While it is down: order requests fail at the gateway (connection refused → error), product reads are unaffected.
- Requests in flight at the kill die. Committed orders are safe (Postgres); their outbox rows are published after
  the restart.
- **Known risks this drill can show:**
  - stock reserved at catalog but the order never saved: the crash form of
    [incident 015](incidents/015-reservation-timeout-leak.md) → the stock check FAILs;
  - an idempotency key left IN_PROGRESS by a request that died between claim and complete: a retry with that key
    gets 409 "in progress" until the hourly cleanup removes keys older than 24 h → "stuck keys" FAILs.
- Kafka consumers of order-service rejoin their group after the restart; lag returns to 0.

**Watch in Grafana:** dashboard 1 (order errors, gateway 5xx), dashboard 3 (outbox, lag).

**Observed:** _(from the run)_

**Fix:** _(if needed)_

---

## Drill 5: Postgres restarted
**Command (VM):** `bash /opt/flashsale/src/scripts/drills/05-postgres-restart.sh`

**Expected:**
- For a few seconds every service's pooled connections break. Requests then fail; incident 008 maps a pool timeout
  to 503 `SERVICE_BUSY` + `Retry-After`. **A 500 here is a finding** (an error type not mapped).
- Hikari replaces broken connections by itself; no service restart needed.
- Kafka listeners that hit the database retry every 2 s (up to 5 min) instead of sending records to the DLT
  (incident 008, KafkaErrorHandling): DLT counts unchanged.
- Outbox relays resume; recovery when every container is healthy again.

**Watch in Grafana:** dashboard 2 (Hikari active/pending/timeouts per service), dashboard 1 (errors by status).
To split 503 from 500 afterwards: `dc logs --since 15m <service> | grep -c 'No database connection available'` vs
`grep -c 'Unexpected error'`.

**Observed:** _(from the run)_

**Fix:** _(if needed)_

---

## Summary
| Drill | Users saw | Data after (invariants) | Recovery time | Finding |
|---|---|---|---|---|
| 1 Redis stop | | | | |
| 2 Kafka stop | | | | |
| 3 Payment slow | | | | |
| 4 order-service kill | | | | |
| 5 Postgres restart | | | | |
