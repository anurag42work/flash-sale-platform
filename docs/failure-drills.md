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

**Observed:** run twice, same result. **While Redis was down: as expected. After Redis came back: requests hung
for up to 20 s → [incident 016](incidents/016-gateway-redis-reconnect-hang.md).**

Run 2 (2026-12-13, `cb2a57b`, drill product 420011; Redis down 05:36:24-05:37:25 UTC, healthy 05:37:32), the clean
one:
- While down: ~100 rate-limiter timeouts per second (= every request at 100 RPS) in the gateway, each followed by
  `Error calling rate limiter lua`: **fail open after 500 ms, as designed**. Catalog: 8 × "Product cache: Redis not
  available, reading from the database" (it logs at most every 10 s): its fallback worked.
- After the start: the gateway's Redis client **did not try to reconnect for 82 s** (attempts 05:36:24, :30, :42, :59,
  then 05:38:21), and reconnected only at **05:38:56**, 91 s after Redis was back.
- Users: **1074 × 504** in Nginx, for requests that started ~05:37:1x-05:38:0x and hung until Nginx's 20 s timeout;
  in those 10-second slots almost every request was a 504, and only 128-272 requests per 10 s got through (normal:
  1000) because k6's 400 VUs were all stuck. k6: 4.66 % errors, p99 20 078 ms, 82.6 of 100 RPS, 6274 dropped (a short
  network drop on the laptop also caused a few `unreachable network` errors; the 504s are server-side).
- Drill script: containers healthy, outbox never older than 1 s, no stuck keys; RECOVERED 7 s after the start by its
  definition (containers + outbox): **that definition missed the user-facing problem**. Orders during the drill:
  467 CONFIRMED, 54 declined.
- Data after: stock conserved (97 121 + 2879 = 100 000), lag 0, DLT 0.

Run 1 (2026-12-12, drill product 410009; plus a few seconds of outage ~11:03:48 from an attempt stopped with Ctrl+C,
whose undo trap started Redis again): the same pattern, **1081 × 504** for requests started ~11:05:40-11:06:40, after
Redis was back at 11:05:52; 5462 rate-limiter timeouts while down.

The check "users with more than one order" FAILED (200) in every drill: not a finding. That check is for the flash
sale (one order per user); baseline users buy many times. Fixed: `ONE_ORDER_PER_USER=0` skips it for drills.

**Fix:** incident 016 (planned). Also: the drill's recovery check should include user-facing errors, not only
containers and the outbox (todo).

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

**Observed** (2026-12-12, `cb2a57b`, drill product 410010; Kafka stopped 16:16:21-16:18:24 UTC): **as expected.**
- **Users noticed nothing**: k6 100.0 RPS, 0 dropped, **0 errors**, p95 130 ms (orders p95 145 ms), all thresholds
  passed.
- Order outbox grew by ~10 rows/s to **1380 unsent** (oldest 138 s); PENDING orders grew the same way; the payment
  outbox kept its 7 rows from the moment Kafka stopped.
- Kafka healthy ~20 s after the start; the order outbox then drained from 1380 to 104 rows in ~13 s.
  **RECOVERED 32 s after Kafka was started** (158 s after the drill began).
- Orders created during the drill (at the end of the script): 372 CONFIRMED, 44 declined, 1164 still PENDING; all
  decided by the after-check (PENDING 0).
- Data after: stock conserved (96 523 + 3477 = 100 000), lag 0, **DLT 0**, no stuck keys (the duplicate-buyer FAIL is
  the check mismatch described under drill 1).

**Fix:** none needed. This is the transactional outbox (incident 003) doing its job.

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

**Observed** (2026-12-13, `cb2a57b`, drill product 420012, k6 hold 8 min; payment-service slow 06:03:19-06:05:24
UTC): **as expected for users and data; the alert did not fire.**
- **Users noticed nothing**: k6 100.0 RPS, 0 dropped, **0 errors**, p95 64 ms (orders p95 89 ms).
- **Circuit breaker worked**: open ~**105 s** of the 125 s slow window (`resilience4j_circuitbreaker_state{state="open"}`
  over 1 h, 15 s steps). PENDING orders stayed at 2-30 during the window: orders failed fast instead of waiting 5 s
  each. A backlog of 299 PENDING (left by the first recreation) drained to 21 in ~12 s.
- Orders created since the drill started: **1570 FAILED `PAYMENT_PROVIDER_UNAVAILABLE`**, 110 CONFIRMED, 11 declined,
  260 PENDING at the script's end (all decided by the after-check: PENDING 0).
- Data after: stock conserved (96 815 + 3185 = 100 000: the stock of all 1907 failed orders came back), lag 0,
  DLT 0. RECOVERED 33 s after the switch back (payment-service restart ~33 s; the consumer then caught up).
- **Alert `CircuitBreakerOpen` reached only `pending`, never `firing`** (`max_over_time(ALERTS{alertname=
  "CircuitBreakerOpen"}[1h])`): the breaker's half-open probe every 10 s restarts the rule's 1-minute `for:` timer.
  Nobody would have been paged during a 2-minute provider outage.
- Design note (not a bug): a slow provider **fails** the order (stock released, the customer must order again)
  instead of keeping it PENDING for a later retry. Trade-off from incident 005 / decision 006: a fast, clear answer
  and stock back for others vs. lost orders.

**Fix:** [incident 018](incidents/018-breaker-alert-flapping.md): the rule now fires when the breaker was open in
more than half of the last 2 minutes (`avg_over_time`, `for: 30s`) instead of "open continuously for 1 minute";
proven with a promtool test that flips open/half-open. **VM rerun: fired** (see "Reruns after the fixes" below).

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

**Observed** (2026-12-13, `cb2a57b`, drill product 420013; killed 06:27:03 UTC, started 06:27:27, healthy
06:27:54): **no data lost; users got 500 instead of 503.**
- Users: **orders 11.50 % errors** (~450 requests ≈ 10 orders/s × ~45 s), orders p95 2040 ms; **product reads 0
  errors**: the failure stayed on the order path. 100.0 RPS, 0 dropped.
- **Every failed order was a 500** (Nginx: 443 × 500 in 11:57:0x-11:57:4x IST), each after ~2 s (= the gateway's
  `connect-timeout: 2000`). A missing downstream service is "temporarily unavailable" (503 + `Retry-After`), not
  "server error": **→ [incident 017](incidents/017-unavailable-dependency-500.md)**. (Open since Day 1: "gateway
  returns 500 when a downstream service is down".)
- Outbox: 4 rows committed just before the kill waited (oldest 44 s) and were published after the restart:
  committed = safe. RECOVERED 51 s after the kill (~27 s of it JVM start after the `start`).
- Data after: **stock conserved** (96 911 + 3089 = 100 000), **0 stuck idempotency keys**, lag 0, DLT 0.
- **Not seen** (not "impossible"): stock reserved without an order (the crash form of incident 015) and keys left
  IN_PROGRESS. Both need the kill to land inside one order's ~50 ms between reserve and save, or between claim and
  complete; at ~10 orders/s that window holds about 0-1 orders at any moment.

**Fix:** [incident 017](incidents/017-unavailable-dependency-500.md): the gateway answers 503 + `Retry-After: 5`
when it can't reach a service (refused, connect timeout, unknown host); proven in `GatewayDownstreamUnavailableTest`.
**VM rerun: 419 × 503 instead of 500**; it also showed the crash form of incident 015 (see "Reruns after the fixes").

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

**Observed** (2026-12-13, `cb2a57b`, drill product 420014; restart 06:44:49 UTC, Postgres healthy within ~11 s):
**recovered by itself; 4 requests got 500.**
- Users: **0.02 % errors** (orders 0 %, product reads 0.02-0.05 %), p95 99 ms, 100.0 RPS, 0 dropped, all thresholds
  passed. No service restarted; Hikari replaced the broken connections by itself.
- Server side: **7 × "No database connection available"** (→ 503 `SERVICE_BUSY`, the incident 008 design) and
  **4 × "Unexpected error" (→ 500)**: `JpaSystemException` in order, catalog (×2) and payment-service; root causes
  3 × `java.sql.SQLException: Connection is closed` (a pooled connection broken by the restart) and 1 ×
  `PSQLException: FATAL: terminating connection due to administrator command` (SQLState 57P01, Postgres shutting
  down), with `Unable to rollback against JDBC Connection` on top. Incident 008 maps only Hikari's pool timeout to
  503; a connection that dies under a request falls through to 500 **→ [incident 017](incidents/017-unavailable-dependency-500.md)**.
  Correction: the grep also counts Spring's "Unexpected error occurred in scheduled task" (outbox relays): payment's
  line was its relay (no HTTP handler), order's most likely too (k6: 0 % order errors). User-facing 500s: most
  likely catalog's 2 product reads.
- Kafka listeners retried instead of dead-lettering: **DLT 0**. Data after: stock conserved (96 597 + 3403 =
  100 000), no stuck keys, lag 0. RECOVERED 38 s after the restart command.

**Fix:** [incident 017](incidents/017-unavailable-dependency-500.md): order and catalog answer 503
`SERVICE_UNAVAILABLE` + `Retry-After: 1` when the database connection is lost under a request (SQLState class 08,
57P01-03, or Hikari's "Connection is closed"); the real exception chains were measured in `DatabaseConnectionLostIT`.
**VM rerun: 21 × 503, 0 × 500** (see "Reruns after the fixes").

---

## Summary
| Drill | Users saw | Data after (invariants) | Recovery time | Finding |
|---|---|---|---|---|
| 1 Redis stop (twice) | while down: nothing (fail open, +500 ms). **After Redis was back: ~1080 × 504 after 20 s** (both runs) | correct | containers 7 s; gateway's Redis client reconnected 91 s after Redis | **Incident 016** |
| 2 Kafka stop 120 s | nothing: 0 errors, p95 130 ms | correct, DLT 0 | 32 s after Kafka start (1380 events drained) | none: the outbox works |
| 3 Payment 5 s for 125 s | nothing: 0 errors; 1570 orders FAILED fast (breaker open ~105 s) | correct, stock released | 33 s | **Alert stayed `pending`**, never fired |
| 4 order-service killed | orders 11.5 % errors for ~51 s, **as 500**; reads unaffected | correct, nothing lost, 0 stuck keys | 51 s | **Incident 017** |
| 5 Postgres restart | 0.02 % errors (7 × 503, **~2 × 500** on product reads; 4 error log lines incl. scheduled relays) | correct, DLT 0 | 38 s | **Incident 017** |

k6 results (`baseline.js`, 100 RPS): warm-up runs after a deploy, not compared:
[12-12 1057Z](../loadtest/results/2026-12-12-1057Z-baseline-100rps.json),
[12-12 1502Z](../loadtest/results/2026-12-12-1502Z-baseline-100rps.json),
[12-13 0532Z](../loadtest/results/2026-12-13-0532Z-baseline-100rps.json). Drills: 1 run 1
[12-12 1110Z](../loadtest/results/2026-12-12-1110Z-baseline-100rps.json), 1 run 2
[12-13 0542Z](../loadtest/results/2026-12-13-0542Z-baseline-100rps.json), 2
[12-12 1621Z](../loadtest/results/2026-12-12-1621Z-baseline-100rps.json), 3
[12-13 0610Z](../loadtest/results/2026-12-13-0610Z-baseline-100rps.json), 4
[12-13 0633Z](../loadtest/results/2026-12-13-0633Z-baseline-100rps.json), 5
[12-13 0650Z](../loadtest/results/2026-12-13-0650Z-baseline-100rps.json).

**Overall (first round):** in all five drills no data was lost or duplicated, and nothing went to a dead-letter
topic. Users saw problems in three: a hang after a Redis restart (016), and the wrong status for an unavailable
dependency (017). One monitoring gap: the circuit-breaker alert never fired.

---

## Reruns after the fixes (2026-12-13, `60edf59`)
Drills 3, 4 and 5 again, same setup (runbook 17, 100 RPS, one drill product each), after incidents 018 and 017 were
deployed. Before drill 3 the new alert rule had to be loaded by hand (`dc kill -s HUP prometheus`, checked in
`/api/v1/rules`): a deploy doesn't reload Prometheus (todo).

| Drill | Users saw | Data after | Recovery | vs. first round |
|---|---|---|---|---|
| 3 Payment 5 s (14:59:54-15:01:58Z), product 430015 | nothing: **0.00 % errors**, p95 181 ms; 1497 orders FAILED fast `PAYMENT_PROVIDER_UNAVAILABLE` | correct: 96 746 + 3 254 = 100 000, DLT 0 | 187 s from the drill start | **Alert `firing`** at 15:01:36Z, **102 s** into the slow window (predicted ~100 s); breaker open ~90 s. **018 proven** |
| 4 order-service killed (15:14:58-15:15:47Z), product 430016 | orders 10.82 % errors, p95 2039 ms; reads 0 errors. Nginx: **419 × 503**, 0 × 500 in the down minute; **3 × 500** at the kill second | **1 unit lost** (99 999 of 100 000), **2 idempotency keys stuck IN_PROGRESS**; DLT 0, lag 0 | 50 s | **017 proven** (503, gateway log 419 × "Service unreachable"). New: the crash form of 015, see below |
| 5 Postgres restart (15:28:20Z), product 430018 | 0.05 % errors, thresholds passed. Nginx: **21 × 503, 0 × 500** | correct: 96 595 + 3 405 = 100 000, no new stuck keys, DLT 0 | 38 s | **017 proven** (5 × "Database connection lost" + 16 × "No database connection available" = 21; 0 HTTP 500) |

**Drill 4: the crash form of incident 015, seen for the first time.** The two stuck keys were created at
**15:14:58.006Z and 15:14:58.011Z**, the second of the SIGKILL (15:14:58Z); Nginx logged **3 × 500**, all
`POST /api/orders` at the same second, with the gateway's reasons `Connection prematurely closed BEFORE response` (2)
and `Connection reset` (1). So: three order requests were inside order-service when it died. Two had claimed their
Idempotency-Key; at least one had reserved its unit at catalog, and its order transaction died with the process →
1 unit reserved without an order. This is exactly the risk the drill listed ("Expected") and the first round didn't
hit (the window is ~50 ms per order). Both are open items planned for **C2** (reservation with id + TTL, incident
015's fix; an `IN_PROGRESS` key older than a few minutes treated as abandoned). The 3 × 500 are not the 017 case
(the service was reachable, the connection broke mid-request): their outcome is unknown, so 503 would be wrong;
**502** is the fitting answer (todo).

k6 results: runs without a drill product (warm-ups, not compared):
[12-13 1147Z](../loadtest/results/2026-12-13-1147Z-baseline-100rps.json) (finished 11:47Z, ~20 min after the 017
deploy; hold 5 m, p95 123 ms, 0 % errors),
[12-13 1444Z](../loadtest/results/2026-12-13-1444Z-baseline-100rps.json) (finished 14:44Z, before drill 3; hold 5 m,
p95 78 ms, 0 % errors). Drills: 3 [12-13 1507Z](../loadtest/results/2026-12-13-1507Z-baseline-100rps.json) (hold 8 m),
4 [12-13 1520Z](../loadtest/results/2026-12-13-1520Z-baseline-100rps.json),
5 [12-13 1534Z](../loadtest/results/2026-12-13-1534Z-baseline-100rps.json).

**Overall (after the fixes):** the alert now fires during a provider outage, and an unreachable service or a lost
database connection answers 503 instead of 500. Still open from the drills: incident 016 (gateway hang after a
Redis restart), the crash form of 015 (C2; fixed since, see below), and 502 for a connection broken mid-request.

---

## Drill 4 after the incident 015 fix (2026-12-19, `8744fdf`)
Same setup (100 RPS, hold 6 m), product 440038, killed 16:06:14Z, started again 16:06:39Z.

- **Stock: nothing lost.** After the load: 96 952 available + 3 047 held + **1 reserved without an order** = 100 000.
  At 16:24:23Z the expiry job had given that unit back: 96 953 + 3 047 = 100 000, reservations 3047 CONFIRMED,
  328 RELEASED (= the 328 FAILED orders), **1 EXPIRED**. In the 2026-12-13 rerun such a unit was lost for good.
  **The crash form of [incident 015](incidents/015-reservation-timeout-leak.md) is proven fixed.**
- **No accepted order lost:** k6 counted 3375 successful order requests; the database has 3047 + 328 = 3375 orders.
- Users: orders 13.42 % errors (523 requests), p95 2101 ms; reads 1 error. Statuses not collected from Nginx this time.
- **Stuck idempotency keys: 4 → 5** (one new). Still open, the next step. Outbox empty, lag 0, DLT 0.
- **Recovery:** every container with a health check was healthy 57 s after the kill, and no outbox row was older than
  1 s from then on. The script still printed "NOT RECOVERED after 300 s": it waited for a health status from Loki,
  which has no health check (it was added in C1, after the last drill). Fixed in `scripts/drills/lib.sh`: a running
  container without a health check counts as healthy, like in the deploy's `wait_healthy`.
- **Reads were slower than in the 2026-12-13 rerun:** product list p50 174 ms / p95 953 ms (then 42 / 116 ms), 95
  dropped iterations. Cause not known. There was no baseline warm-up after the deploy, and Loki + Alloy are new since
  then; neither was tested as the cause (todo).

k6 result: [12-19 1612Z](../loadtest/results/2026-12-19-1612Z-baseline-100rps.json).

---

## Drill 4 after the incident 019 fix (2026-12-20, `d9742b0`)
Same setup (100 RPS, hold 6 m), product 450039, killed 06:58:10Z, started again 06:58:33Z.

- **All 8 invariant checks PASS:** stock 96 807 available + 3 193 held = 100 000, 0 units waiting for expiry, lag 0, DLT 0.
- **No accepted order lost:** k6 counted 3562 successful order requests; the database has 3193 + 369 (FAILED) = 3562.
- **Idempotency keys:** 0 IN_PROGRESS with an order. Abandoned keys 1 before and 1 after: this kill left no new one. The
  takeover was shown separately with a key made by hand ([incident 019](incidents/019-stuck-idempotency-keys.md)).
- Users: orders 10.41 % errors (414 requests), p95 2050 ms; reads 0 errors. Statuses not collected from Nginx.
- **Recovery:** 49 s after the kill; the script printed RECOVERED (the Loki fix in `lib.sh` works).
- **Reads:** product list p50 103 ms / p95 272 ms. The run just before, without a drill, had 48 / 60 ms, but the warm-up
  before that had 110 / 280 ms. So slow and fast runs alternate and the drill itself is not shown to be the cause (todo).

k6 results: warm-up [0630Z](../loadtest/results/2026-12-20-0630Z-baseline-100rps.json), without a drill
[0646Z](../loadtest/results/2026-12-20-0646Z-baseline-100rps.json), drill
[0703Z](../loadtest/results/2026-12-20-0703Z-baseline-100rps.json).
