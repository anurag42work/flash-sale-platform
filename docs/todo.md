# Todo

Open items from reviews, by severity. Each one says where it's planned. Fixed items are removed (git history keeps them).
Source: Day 1 review (step 1.8, 2026-11-23) unless noted.

## High

- [ ] **A release after a commit with an unknown outcome** (source: decision 025). If the connection breaks exactly while
  the order commits, order-service releases the stock although the order may exist → that order has no stock. Fix:
  after such an error, check whether the order exists before releasing (or leave it to the TTL).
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

- [x] **Prove the incident 019 fix on the VM** → **Done** (2026-12-20): drill 4 passes every check, and a retry with a key
  made to look abandoned got 202 ([incident 019](incidents/019-stuck-idempotency-keys.md)).
- [ ] **Some 100 RPS runs have slow product reads, others don't** (source: drill 4 after the 015 fix). Product list p50 / p95:
  42 / 116 ms (2026-12-13, drill), 174 / 953 (2026-12-19, drill), then on 2026-12-20 110 / 280 (warm-up), **48 / 60** (no
  drill), 103 / 272 (drill). The good run has Loki + Alloy and the 015 + 019 fixes, so they don't always slow reads
  down. Server side (Prometheus, 4 min per run): gateway p50 4 / 10 / 9 / 4 / 7 ms and p95 20 / 40 / 36 / 19 / 28 ms, in the same
  order. So the services are a little slower in the slow runs, but most of the extra 55-130 ms is outside their measured
  time: network, laptop or Nginx, not separated yet. Next slow run: measure the connect time from the laptop during it.
- [ ] **A flash sale right after a deploy fails** (source: C2b, 2026-12-20). 200 users, same service code: 132 unexpected
  answers on freshly started services, 0 after 6 min of 100 RPS ([performance.md](performance.md), flash sale). The
  readiness check says "healthy" long before the services are fast. → C2b: `deploy.sh` runs `warm-up.sh` (40 rounds: 0
  unexpected after a restart). Still open: prove it with a real deploy (the first one, `e521ec3`, still ran the old `deploy.sh`: 84 unexpected). Users can reach the services during the warm-up.
- [ ] **4 orders answered 500 "Unexpected error" in a burst** (source: C2b, 2026-12-20 09:05Z, 10 warm-up rounds). Every other
  failed catalog call was a clean 503. Log: 4 × `IOException: closed` while reading catalog's answer. Probably the 2 s read
  timeout fired after the headers had arrived: Spring then throws a plain `RestClientException`, which `CatalogClient`
  doesn't catch. Prove it with a test (headers at once, body too late), then answer 503. → C2b, next.
- [ ] **A connection broken mid-request answers 500** (source: failure drill 4 rerun, 2026-12-13). 3 ×
  `POST /api/orders` at the SIGKILL second: gateway `Connection prematurely closed BEFORE response` (2) /
  `Connection reset` (1) → 500. Not incident 017's case (the service was reachable) and not 503 (the outcome is
  unknown: one unit was already reserved). Fix: map these in the gateway to **502 Bad Gateway** (client checks its
  order with the same Idempotency-Key). → after step 5.2, plan with the user.
- [x] **A deploy doesn't load changed alert rules** → **Done** (branch chore/deploy-reload-prometheus, 2026-12-13):
  `deploy.sh` / `manual-deploy.sh` send SIGHUP to Prometheus after "all healthy" and wait for a successful reload
  newer than the signal (decision 014). (source: incident 018 VM proof: Prometheus had run 13 days with the old
  `CircuitBreakerOpen` rule; loaded by hand with `dc kill -s HUP prometheus`.)
- [x] **A deploy doesn't load changed Grafana datasources** → **Done** (branch chore/c1-wrap-up, 2026-12-14):
  `deploy.sh` / `manual-deploy.sh` call Grafana's provisioning reload API after "all healthy" and fail if it doesn't
  answer "Datasources config reloaded" (decision 024). (source: C1 deploy: the new Loki datasource was missing
  because Grafana, up 13 days, reads datasource files only at start; loaded by hand with the same API.)
- [ ] **Gateway has no circuit breaker per route** (Day 1 review). The 500 part is fixed
  ([incident 017](incidents/017-unavailable-dependency-500.md): 503 + Retry-After when a service can't be reached,
  services 503 on a lost DB connection). Still: while a service is down every request waits the 2 s connect timeout
  (drill 4: orders p95 2040 ms). Spring Cloud CircuitBreaker per route would fail fast (new library: ask first).
  → Continuation plan.
- [ ] **Drill "RECOVERED" ignores user errors** (source: failure drill 1, 2026-12-13). The drill printed RECOVERED 7 s
  after Redis came back while users got 504s for another ~70 s (incident 016). Add a user-facing check (e.g. gateway
  5xx rate from Prometheus) to `wait_recovered`. → with the incident 016 fix.
- [ ] **Rate limiter running open unnoticed** (source: step 2.7). With Redis down, limits are off (fail open, by design).
  Alert on Redis being unreachable / limiter errors. → Day 4 (step 4.1). Drill 1 (2026-12-13) also showed the limiter
  hanging requests after a Redis restart: [incident 016](incidents/016-gateway-redis-reconnect-hang.md).
- [ ] **No alert when messages land on a DLT** (source: step 2.4). Add a metric (DLT end offsets or a counter in
  the recoverer) and a Grafana alert. → Day 4 (step 4.1).
- [x] **Image builds still download every dependency from Maven Central** → **Done** (branch
  build/jars-outside-docker, 2026-12-13): the publish jobs build the images from the jars the CI test job built and
  tested (decision 011 section 10). (source: Deploy runs 49085822960 and 49094408780, merges of PRs #42/#43: **429
  Too Many Requests** on the first file, `spring-boot-starter-parent:pom:3.5.16`; re-runs passed.)
- [x] **CI `stack` job still builds its images with Maven inside Docker** → **Done** (branch ci/stack-prebuilt-jars,
  2026-12-14): the job builds the jars on the runner from the Maven cache and the images from them
  (`JAR_FROM=jar-prebuilt`, decision 011 section 10); a failed build prints its output. (source: auth-service image
  build failed ~40 s into the `mvn package` step 3 times: CI 49100231389 (PR #45), 49252891454 (PR #50),
  49257922047 (PR #51); re-runs passed; the cause was hidden by `--quiet` + `mvn -q`.)
- [ ] **`ProductCacheIT.manyRequestsOnAColdKeyLoadFromTheDatabaseOnce` failed once in CI** (source: CI 49257922047,
  PR #51, 2026-12-14): "50 requests at once on a cold page -> 3 SQL statements (single-flight: <= 2)"; the re-run and
  every earlier run passed (laptop full run the same morning: green). Not proven whether it's test timing on a busy
  runner or a gap in the single-flight (a request that misses Redis just after the loader finished and left the
  in-flight map). Next time: log which requests ran the extra statement. → next touch of the product cache.
- [x] **Every image build downloads Maven from Maven Central** → **Done** (branch build/maven-image, 2026-12-02):
  build stage `FROM maven:3.9.16-eclipse-temurin-21`, decision 011 section 9. (source: Deploy run 46474498562, 2026-11-30: all 5
  `publish` jobs failed on `wget: Failed to fetch .../apache-maven-3.9.16-bin.zip`; a re-run passed). The wrapper's
  download is the single point of failure of every deploy. Options: build stage `FROM maven:3.9.16-eclipse-temurin-21`
  (no wrapper download), or retry the download. → when it happens again. **Happened again:** Deploy run
  46684969577 (2026-12-01, merge of PR #30): same error 0.16 s into the catalog `publish` build, the other 4 cancelled; first re-run: all 5 failed the
  same way; second re-run passed. Same image downloads fine from the laptop (HTTP 200), so likely the runner IPs or
  the wget client being refused (not proven: the wrapper runs wget quietly). Planned fix (user postponed):
  `FROM maven:3.9.16-eclipse-temurin-21` build stage.
- [ ] **Login brute-force protection is weaker during a load-test window** (source: step 4.3). The raised
  `RATE_LIMIT_LOGIN_*` values apply to every client, not only k6. Keep windows short, remove them right after
  (runbook 15). A client allow-list would avoid it, at the cost of a bypass in the gateway.
- [ ] **The idle VM uses 21 % CPU** (source: step 4.3, `vmstat` with no load). One known contributor: Kafka's health
  check starts a JVM (`kafka-broker-api-versions.sh`) every 15 s. Measure before changing (e.g. a cheaper check, longer
  interval). → step 4.4 candidate. Measured 2026-12-20 (`docker stats`): the Kafka container jumps to 65-100 % of one core for
  ~4 s, about every 19 s, on a VM with 2 cores.

## Low

- [ ] **`OrderFlowIT.slowCatalogReturns503AfterTheReadTimeout` is timing-flaky** (source: incident 008, 2026-12-02). Read
  timeout 500 ms, assert < 1500 ms; one run took 1618 ms while 15 IT classes ran on the laptop, then passed 2 of 2 alone.
  Fix: measure from the server side or widen the margin (catalog delay 3 s, assert < 2.5 s). → Next test touch-up.
- [ ] **Single load-test runs at saturation are too noisy to compare** (source: incident 008 A/B, 2026-12-03). The same
  code at 300 RPS gave p95 2437-2514 ms on 12-02 and 1582 ms on 12-03; the two 12-02 baseline runs differed 6.71 % vs
  0.46 % errors. Repeat each run near the limit 3× (same day, alternating versions) and report the spread. → Day 5,
  before the final numbers. **Final review (2026-12-14):** where the resume compares versions it uses same-day runs
  (incident 009: 2 runs before, 2 after + a warm-up not compared; incident 008 A/B). A 3× repeat of the 300 RPS step
  was not done. → Continuation plan (load tests).
- [ ] **Sent outbox rows and `processed_events` are never deleted** (source: steps 2.2, 2.3, Day 2 review). One daily cleanup per
  service: `DELETE FROM outbox WHERE sent_at < now() - 7 days` and `DELETE FROM processed_events WHERE processed_at < now() - 7 days`.
  7 days must stay longer than any redelivery (DLT replays included), or a late duplicate is processed again. → Day 4 tuning.
- [ ] **Order creation reserves stock one item at a time over HTTP** (source: Day 2 review). Latency grows with the number of
  lines (each up to the 2 s read timeout). Options: one batch reserve endpoint, or parallel calls. → Day 4 (measure first).
- [x] **The correlation id stops at Kafka** → **Done in step 4.2** (found still open in the final review, 2026-12-14):
  the gateway sets `correlationId` + `userId` as trace baggage; it crosses HTTP, the outbox (`trace_headers`) and
  Kafka headers, and every service's JSON log line carries `traceId`, `correlationId`, `userId`
  ([decision 015](decisions/015-tracing-logs.md); CI checks one trace per order across 4 services).
- [ ] **Order total can overflow `numeric(12,2)`**: price allows 10 integer digits, × quantity 100 × 50 lines.
  The save fails with a 500 *after* stock was reserved (since 2.2 the reservations are released, but the user gets a 500).
  Fix: cap the order total (or the price) and reject with 422 before reserving.
- [ ] **Expired/revoked refresh tokens are never deleted.** Add a scheduled cleanup (like the idempotency one)
  and an index on `expires_at`.
- [ ] **Product sort by name/price has no index** (full sort). Fine at 10k rows; measure on Day 4.
- [ ] **No `aud` (audience) claim in the JWT.** Only one audience exists today; add it if more clients/APIs appear.
- [ ] **A request with an invalid token on a public route gets 401** (the resource server checks any bearer token).
  Standard behaviour; revisit only if clients complain.

## Deliberate (kept for incident demos)

- [ ] Order list loads items lazily per order (N+1). → Incident 006, Day 4.
- [x] **Image build: `./mvnw` step fails on GitHub runners** → **Done** with the entry above (no `./mvnw` in images). (CI run 46713250807, 2026-12-01, PR #32: `stack` job,
  auth-service image build fails ~13 s in on the Dockerfile `RUN ... ./mvnw` step; the log has no wget line, so the
  cause is not proven, but it is the same step as the Maven download failures in the Deploy runs). Third time in one
  day, now in CI too. Fix candidate: `build/maven-image` (see the Maven Central entry above).
- [x] No index on `orders (user_id, created_at)`. → Incident 007, Day 4. Done: V7, decision 018.
