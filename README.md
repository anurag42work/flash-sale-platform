# Flash-Sale Order Platform

A flash sale is the hardest few minutes an online shop has: thousands of buyers hit "order" at the same second for
a product with little stock. This project is a small order system (Spring Boot microservices, Kafka, Postgres,
Redis) built to **reproduce** the problems that show up then (overselling, duplicate orders, lost events, slow or
unavailable dependencies, an exhausted database pool, a slow query under load), **prove each one with a failing
test or a load test, fix it, and measure the result**. It runs live on a free 2-core ARM VM, deployed by CI/CD,
with metrics, alerts and traces.

Every number below was measured; each one links to where and how. Design notes: [docs/design.md](docs/design.md),
open items: [docs/todo.md](docs/todo.md).

## Architecture

```mermaid
flowchart LR
    client([Client / k6]) -->|HTTPS| nginx[Nginx<br/>TLS]
    nginx --> gw[gateway-service<br/>JWT check, rate limit,<br/>routing, tracing start]
    gw --> auth[auth-service<br/>login, RS256 JWT, JWKS]
    gw --> cat[catalog-service<br/>products, stock]
    gw --> ord[order-service<br/>orders, idempotency,<br/>outbox, saga]
    ord -->|reserve stock, HTTP| cat
    ord -->|order.created| kafka[(Kafka<br/>KRaft)]
    kafka -->|order.created| pay[payment-service<br/>mock provider behind<br/>timeout, retry, breaker]
    pay -->|payment.completed / failed| kafka
    kafka -->|payment.*| ord
    kafka -->|order.failed: release stock| cat
    gw --- redis[(Redis<br/>rate limits)]
    cat --- redis2[(Redis<br/>product cache)]
    auth --- pg[(PostgreSQL 16<br/>one database per service)]
    cat --- pg
    ord --- pg
    pay --- pg
    subgraph Observability
        prom[Prometheus<br/>5 alert rules]
        graf[Grafana<br/>5 dashboards]
        zip[Zipkin<br/>traces]
        loki[Loki<br/>logs, via Alloy]
    end
```

(The two Redis boxes are one Redis instance.) Services talk REST for reads and the stock reservation, and Kafka for
every state change. Each service owns its database: no cross-service joins.

| Module | Port | Database | Role |
|---|---|---|---|
| gateway-service | 8080 | none (Redis for rate limits) | Single entry point: JWT check (JWKS), routing, identity headers, correlation id, rate limiting, 503 when a service can't be reached |
| auth-service | 8081 | auth_db | Register/login, RS256 access tokens, rotating refresh tokens, JWKS |
| catalog-service | 8082 | catalog_db | Products and stock (atomic reservation), product cache in Redis; releases stock on `order.failed` |
| order-service | 8083 | order_db | Orders, Idempotency-Key, reserves stock at catalog, transactional outbox, order side of the payment saga, stuck-order reconciliation job |
| payment-service | 8084 | payment_db | Consumes `order.created`, charges a mock provider (latency, decline and error rate set by env) through Resilience4j, publishes the result via its outbox |
| common-lib | – | – | Event records and envelope, Kafka error handling, tracing helpers, database error classification |

**Stack:** Java 21, Spring Boot 3.5, Spring Cloud 2025.0 (Gateway), Spring Security (resource server), Spring Data
JPA, PostgreSQL 16 + Flyway, Redis 7, Apache Kafka 3.9 (KRaft), Resilience4j, Micrometer, Prometheus, Grafana,
Zipkin, Loki + Grafana Alloy, Testcontainers, k6, Docker Compose, GitHub Actions, Oracle Cloud (ARM).

## Live system

The full stack (13 containers) runs on an **Oracle Cloud Always Free VM: Ampere A1 (arm64), 2 OCPU / 12 GB RAM**,
behind Nginx with Let's Encrypt (`https://<domain>/api/...`; Grafana at `/grafana/` behind basic auth). Every merge to
`main` is tested and deployed automatically ([CI/CD](#cicd-and-deploy)). How the VM was set up, step by step:
[docs/deploy/oracle-vm.md](docs/deploy/oracle-vm.md).

## Production problems reproduced and fixed

Each row: the problem made visible first (a failing test or a load test), then the fix, then the same measurement
again. Laptop = Intel i5-8265U, 8 GB, Testcontainers; VM = the live 2-core VM under load from the laptop (k6).
Numbers 010-014 are reserved for the next steps (see [What I'd do next](#what-id-do-next)).

| # | Problem | Measured before | Fix | Measured after | Write-up |
|---|---|---|---|---|---|
| 001 | Overselling under concurrent reservations | 200 buyers, 50 in stock: **200 sold** (150 oversold), 3 of 3 runs | Atomic `UPDATE ... SET available = available - :qty WHERE available >= :qty` + `CHECK (available >= 0)` | **50 sold, 150 × 409**, stock 0, 3 of 3 runs | [incident](docs/incidents/001-overselling.md) |
| 002 | Duplicate order on a client retry | Same request twice: **2 orders**, stock taken twice | Required `Idempotency-Key`; the stored response is replayed | 1 order; 20 concurrent requests with one key → **1 order**, stock taken once | [incident](docs/incidents/002-duplicate-orders.md) |
| 003 | Dual write: order saved, event lost | Kafka send fails after the commit: **0 of 1 events** | Transactional outbox: order + event row in one transaction, `SKIP LOCKED` relay | 1 of 1; Kafka paused: all 5 events delivered **690 ms** after it was back | [incident](docs/incidents/003-dual-write.md) |
| 004 | Poison message / failing event dropped | Bad JSON and an 8 s DB outage: both **lost**, 0 on any DLT | Backoff (3 attempts) then `<topic>.DLT`; bad data straight to the DLT; `scripts/dlt.sh` replays | Bad JSON: 1 attempt → DLT; outage: 3 attempts → DLT → replayed → payment created | [incident](docs/incidents/004-poison-message.md) |
| 005 | Slow payment provider (5 s) | 50 orders: **5 decided, 45 PENDING** after 30 s | Resilience4j timeout 2 s, retry with jitter, circuit breaker, bulkhead; fallback FAILED (stock released) | **50 of 50 decided in 5.9-6.3 s** | [incident](docs/incidents/005-slow-payment.md) |
| 006 | N+1 queries on the order list | **22 SQL** per page of 20 orders; VM CPU 67 % at 100 RPS | Fetch the page, then all items in one query | **3 SQL**; VM CPU 59 % (latency at this load unchanged: honest result in the write-up) | [incident](docs/incidents/006-n-plus-one.md) |
| 007 | Missing index on `orders(user_id, created_at)` | Page query 1.700 ms, 278 pages read; order list at 200 RPS **failed** (p95 2694 ms, CPU 97 %) | Composite index (Flyway V7) | **0.148 ms**, 14 pages; 200 RPS **passed** (p95 273 ms, CPU 66 %) | [incident](docs/incidents/007-missing-index.md) |
| 008 | Database pool exhaustion | Requests queued up to **7.2 s** for a connection (30 s allowed) | Connection wait at most 2 s → 503 `SERVICE_BUSY` + `Retry-After`; leak detection for connections held > 10 s | Wait max **2.1-2.7 s**, overload answered fast with 503. Same-day A/B: the fix costs nothing at 200 RPS; at 300 RPS the VM's CPU is the limit for every version | [incident](docs/incidents/008-pool-exhaustion.md) |
| 009 | Product reads hammer the database | Full mix 200 RPS **failed**: p95 1420 ms, 1.24 % errors, CPU 94 % | Cache-aside in Redis (versioned list keys, TTL with jitter, single-flight against stampedes, fail open) | **Passed**: p95 112-116 ms, 0 errors, CPU 81-82 %; list cache hits 94 % | [incident](docs/incidents/009-product-cache.md) |
| 015 | Stock lost when catalog answers after order-service's timeout | Flash sale 200 shoppers / 100 units: **28 units lost** (reserved, no order) | Every reservation has a name (order id, product id), a status and a TTL; release by that name is idempotent | Same run: **0 units lost**. Order-service killed mid-order (drill 4): its unit came back by itself after the 15 min TTL | [incident](docs/incidents/015-reservation-timeout-leak.md) |
| 016 | Gateway requests hang after a Redis restart | Drill 1, twice: **~1080 × 504** after Redis was back (its client reconnected 91 s later) | Narrowed, not proven: the Redis client reconnects late and the rate limiter's call has no timeout of its own | **Open** | [incident](docs/incidents/016-gateway-redis-reconnect-hang.md) |
| 017 | Unavailable dependency answered 500 ("our bug") | Drill 4 (order-service killed): **443 × 500**; drill 5 (Postgres restart): 500s on product reads | Gateway: unreachable service → 503 + `Retry-After`; services: lost DB connection (SQLState 08 / 57P0x, measured in a test) → 503 | Drill 4: **419 × 503, 0 × 500**; drill 5: **21 × 503, 0 × 500** | [incident](docs/incidents/017-unavailable-dependency-500.md) |
| 018 | Circuit-breaker alert never fired | Drill 3: breaker open ~105 s of 125 s, alert only **pending** | Alert on the share of time open (`avg_over_time ... [2m] > 0.5`), promtool test with an open/half-open flip | Drill 3 again: **firing 102 s** into the outage (predicted ~100 s) | [incident](docs/incidents/018-breaker-alert-flapping.md) |
| 019 | Idempotency key blocked after a crash | Retry with an abandoned key: **409** for up to 24 h; an order could exist without its stored response | Key completed in the order's transaction; a retry takes over a key unfinished for > 1 min, and the old owner can't save any more | Tests: retry → 202, **1 order**, also with 20 retries at once; on the VM a retry took over a key made to look abandoned → **202**, sent again → the same order | [incident](docs/incidents/019-stuck-idempotency-keys.md) |
| 020 | Answer that breaks off half-way gave 500 | Flash sale, 200 users: **4 × 500** among 37 failed orders | Every failed call to catalog → 503; the reconciliation job skips only the affected order | Tests: the timeout fires while the body is read → unavailable (503) instead of an unhandled exception | [incident](docs/incidents/020-late-answer-500.md) |

Every choice with its alternative and trade-off: [docs/decisions/](docs/decisions/) (25 records).

## Performance

Live VM (2 OCPU / 12 GB), load from the laptop over the internet (~65 ms round trip), `k6`. Full table, setup and
the raw JSON of every run: [docs/performance.md](docs/performance.md).

**Full mix** (`loadtest/baseline.js`: 80 % product list, 10 % product detail, 10 % orders; 200 users, open model):

| Date | Code | Target RPS | Achieved | p50 / p95 / p99 | Errors | VM CPU | Result |
|---|---|---:|---:|---|---:|---:|---|
| 2026-11-30 | before Day 4 | 100 | 100.0 | 42 / 59 / 111 ms | 0 % | – ¹ | passed |
| 2026-11-30 | before Day 4 | 200 | 185.2 | 1120 / 3302 / 4842 ms | 0.32 % | 98 % | **failed** |
| 2026-12-03 | after 006-009 | 200 | 200.1 | 47 / 112 / 208 ms | 0 % | 81 % | **passed** |
| 2026-12-03 | after 006-009 | 300 | 287.3 | 649 / 1866 / 3234 ms | 0 % | 97 % | failed: the VM's CPU is the limit |

¹ Measured 58 %, but the sample probably included k6's setup (see the note in performance.md): not used.

So the breaking point of the full mix moved from **between 100 and 200 RPS** to **between 200 and 300 RPS** on the
same VM, by fixing measured bottlenecks one at a time.

**Volume** (`loadtest/volume.js`, 2026-12-04): the same mix at 200 RPS for 10 minutes: **120 001 requests, 0 failed,
p50 42 ms, p95 67 ms, p99 160 ms**, VM CPU 74 %.

**Flash sale** (`loadtest/flash-sale.js`, one product, everyone orders at the same moment, every 10th shopper retries
with the same key):

| Date | Shoppers | Stock | Accepted | Out of stock | Other | Stock check after |
|---|---:|---:|---:|---:|---|---|
| 2026-12-04 | 20 | 10 | 10 | 10 | – | PASS (no overselling, 1 retry replayed) |
| 2026-12-04 | 200 | 100 | 72 | 5 | **123 × 503** (order p95 5.7 s) | **FAIL: 28 units lost** → [incident 015](docs/incidents/015-reservation-timeout-leak.md) |
| 2026-12-19, after the 015 fix | 200 | 100 | 85 | 48 | **67 unexpected** (order p95 5.9 s) | **PASS: 0 units lost** |

No run oversold and no buyer got two orders. The stock is now correct, but the burst is still too slow: 67 of 200
shoppers got neither an order nor "out of stock". That's the next fix. Larger shopper counts were not run (not measured).

## Failure drills

Five drills on the live VM under 100 RPS ([docs/failure-drills.md](docs/failure-drills.md), scripts in
`scripts/drills/`, each undoes itself on exit): what users saw, whether data stayed correct (stock conservation,
duplicates, stuck keys, outbox, Kafka lag, dead-letter topics), and how long recovery took.

| Drill | Users saw | Data after | Finding |
|---|---|---|---|
| 1 Redis stopped 60 s | nothing while down (rate limiter fails open); **~1080 × 504 after Redis came back** | correct | incident 016 (open) |
| 2 Kafka stopped 120 s | nothing: 0 errors | correct, 1380 outbox events drained in 32 s | none: the outbox works |
| 3 Payment provider 5 s for 2 min | nothing: 0 errors; ~1500 orders failed fast instead of hanging | correct, stock released | alert never fired → incident 018, **fixed: fires at 102 s** |
| 4 order-service killed (SIGKILL) | orders failed while it was down (~50 s) | first round correct; rerun: **1 unit lost, 2 idempotency keys stuck** (requests in flight at the kill); after the 015 fix: **stock correct**, 1 more key stuck | 500 instead of 503 → incident 017, **fixed: 419 × 503**; the crash form of 015, **fixed: the unit came back after its TTL**; stuck keys → incident 019, **fixed: no unfinished key with an order, all checks pass** |
| 5 Postgres restarted | 0.02-0.05 % errors | correct | 500s on a lost connection → incident 017, **fixed: 21 × 503, 0 × 500** |

Nothing was ever duplicated and nothing went to a dead-letter topic.

## Observability

- **Prometheus** scrapes all 5 services every 15 s and evaluates 5 alert rules (error rate, p95, consumer lag,
  circuit breaker, service down), each with promtool unit tests in CI. A deploy reloads the rules.
- **Grafana**: 5 dashboards from git (service overview, JVM + Hikari pool, Kafka lag + outbox, Resilience4j,
  business metrics).
- **Tracing**: one order is one trace from the gateway through Kafka and the outbox to payment and back (Zipkin),
  and every JSON log line carries `traceId`, `correlationId` and `userId`.
- **Logs**: Grafana Alloy ships every container's lines to **Loki** (3 days), labelled only by service, container
  and level, so one order's lines are found by `correlationId` or `traceId` at query time. An error line links to
  its trace in Zipkin, and a span links back to all log lines of its trace.

Design: [decision 014](docs/decisions/014-metrics.md), [decision 015](docs/decisions/015-tracing-logs.md),
[decision 024](docs/decisions/024-logs-loki-alloy.md).

![The 5 provisioned dashboards in the folder "Flash sale"](docs/img/grafana-dashboards.png)
![Dashboard 2 on the VM: heap, GC, CPU, threads and the Hikari pool per service](docs/img/grafana-jvm-hikari.png)
![One order as one trace: gateway, order, catalog, outbox, Kafka, payment, back to order (16 spans)](docs/img/trace-waterfall.png)
![A declined order's log lines in Loki, found by its correlationId; the traceId field links to the trace](docs/img/c1-log-line-trace-link.png)
![From the log line to the trace: logs on the left, the same order's trace (19 spans, 4 services) on the right](docs/img/c1-log-to-trace.png)

## Order flow (async saga over Kafka)

`POST /api/orders` answers **202 Accepted** once the order is saved as PENDING. Payment happens afterwards, driven by
events, and the order ends **CONFIRMED** or **FAILED** (with its stock given back).

```mermaid
sequenceDiagram
    autonumber
    actor C as Client
    participant G as gateway
    participant O as order-service
    participant CA as catalog-service
    participant K as Kafka
    participant P as payment-service
    participant PR as payment provider (mock)

    C->>G: POST /api/orders + JWT + Idempotency-Key
    G->>O: route (rate limit, X-User-Id from the JWT)
    O->>CA: reserve stock (HTTP, per item)
    CA-->>O: reserved (atomic UPDATE ... WHERE available >= qty)
    Note over O: ONE transaction: order PENDING + outbox row (OrderCreated)
    O-->>C: 202 Accepted (Location: /api/orders/{id})
    O->>K: outbox relay publishes order.created (SKIP LOCKED, waits for ack)
    K->>P: order.created
    Note over P: skip if eventId already in processed_events
    P->>PR: charge(orderId = idempotency key)<br/>timeout, retry, circuit breaker, bulkhead
    PR-->>P: approved / declined
    Note over P: ONE transaction: processed_events + payment row + outbox row
    P->>K: relay publishes payment.completed or payment.failed

    alt payment completed
        K->>O: payment.completed
        Note over O: processed_events + UPDATE ... SET CONFIRMED WHERE status = 'PENDING'
    else payment failed (declined, or provider unavailable)
        K->>O: payment.failed
        Note over O: processed_events + FAILED WHERE status = 'PENDING' + outbox row (OrderFailed)
        O->>K: relay publishes order.failed
        K->>CA: order.failed
        Note over CA: processed_events + stock released (once)
    end

    C->>G: GET /api/orders/{id}
    G->>O: route
    O-->>C: CONFIRMED / FAILED
```

| Problem | What happens | Where |
|---|---|---|
| Kafka down while ordering | Orders still get 202; events wait in the outbox and go out when Kafka is back | [incident 003](docs/incidents/003-dual-write.md), drill 2 |
| The same event delivered twice | Every consumer records the eventId in `processed_events` in the same transaction as its change, and acks only after the commit | [decision 004](docs/decisions/004-saga-stock-release.md) |
| A message that can't be processed | Retried with backoff, then parked on `<topic>.DLT`; bad data goes there at once (`scripts/dlt.sh` lists and replays) | [incident 004](docs/incidents/004-poison-message.md) |
| Payment provider slow or down | Timeout, retries, circuit breaker; the payment ends FAILED `PROVIDER_UNAVAILABLE` and the stock is released | [incident 005](docs/incidents/005-slow-payment.md), drill 3 |
| An order's payment event never arrives | Every 60 s a job settles orders PENDING for more than 10 min with payment-service's answer | [decision 007](docs/decisions/007-stuck-order-reconciliation.md) |

Status changes only happen from PENDING, so late or repeated events can't move an order twice.

## API

Clients only talk to the gateway. All errors are RFC 7807 `application/problem+json`: `400` lists invalid fields
under `errors`; `503` (with `Retry-After`) means "temporarily unavailable, try again"; an unexpected `500` never
contains internal details.

| Path (gateway) | Routed to | Token |
|---|---|---|
| `/api/auth/**` | auth-service | no |
| `GET /api/products/**` | catalog-service | no |
| other `/api/products/**` | catalog-service | yes (ADMIN) |
| `/api/orders/**` | order-service | yes |
| anything else (including `/internal/**`) | nothing | denied (401) |

| Endpoint | Result |
|---|---|
| `POST /api/auth/register` | 201 user; 400 invalid input; 409 email taken |
| `POST /api/auth/login` | 200 `accessToken` (RS256 JWT, 15 min) + `refreshToken`; 401 wrong credentials |
| `POST /api/auth/refresh` | 200 new token pair (rotation); 401 invalid, expired or reused token (reuse revokes the session) |
| `POST /api/auth/logout` | 204, the session's refresh tokens are revoked |
| `GET /api/products` | public; `page`, `size` (max 100), `sort` = `id`/`name`/`price` + `,asc`/`,desc` |
| `GET /api/products/{id}` | public, with current stock; 404 if missing |
| `POST /api/products`, `PUT /api/products/{id}` | ADMIN only; 409 duplicate SKU |
| `POST /api/orders` | **`Idempotency-Key` required**. 202 PENDING order; same key again → same 202 + `Idempotent-Replayed: true`. 400 missing key, 409 `OUT_OF_STOCK`, 409 `IDEMPOTENCY_KEY_IN_PROGRESS`, 422 unknown product or key reused with another body, 503 catalog or database temporarily unavailable |
| `GET /api/orders/{id}` | own order only; `status` PENDING, then CONFIRMED or FAILED |
| `GET /api/orders` | own orders, newest first, paged |

**Rate limits** (Redis token bucket, per user with a token, otherwise per IP; over the limit → 429 with
`Retry-After`): login 5 at once then 1 per 12 s per IP; orders 5 at once then 2 per second per user; other routes
higher. If Redis is down, requests are not limited (fail open). [Decision 008](docs/decisions/008-rate-limiting.md).

## Run locally

Requirements: JDK 21, Docker. The `./mvnw` wrapper downloads Maven. On Windows use Git Bash (or `.\mvnw.cmd` in
PowerShell).

```bash
# 1. Once: secrets and JWT signing keys (.env and keys/ are git-ignored)
cp .env.example .env                 # then change every password
scripts/gen-dev-keys.sh

# 2. Infrastructure in one command: Postgres, Redis, Kafka (~1.4 GB of memory)
docker compose -f deploy/compose.infra.yml up -d

# 3. One service per terminal, small JVM (-Xmx256m), dev profile (catalog seeds 10 000 products)
scripts/run-local.sh catalog
curl http://localhost:8082/actuator/health            # {"status":"UP",...}
```

Each JVM uses ~200-250 MB; on an 8 GB laptop run 1-2 services for everyday work, or auth + catalog + order + gateway
for the full flow through `localhost:8080`. The whole stack with observability (13 containers) is
`docker compose -f deploy/compose.yml -f deploy/compose.obs.yml up -d` on a machine with enough memory (the VM).
`run-local.sh` listens on 127.0.0.1 only: catalog and order trust the gateway's identity headers.

## Test

```bash
./mvnw -pl order-service -am verify     # one module: unit tests + Testcontainers ITs
./mvnw clean verify                     # everything (what CI runs)
```

- `*Test` classes run with Surefire (no Docker); `*IT` classes with Failsafe against a real Postgres and Kafka
  (Testcontainers), so Docker must be running.
- The proofs of the incidents are tests that print their before/after line (e.g. `InventoryConcurrencyIT` for 001,
  `DatabaseConnectionLostIT` for 017); alert rules are tested with `promtool test rules`.
- Load tests: `k6 run loadtest/<script>.js` against the VM ([runbook section 15](docs/deploy/oracle-vm.md)).

## CI/CD and deploy

- **Every pull request** (`.github/workflows/ci.yml`): `test` (`./mvnw verify`, all modules, Testcontainers),
  `stack` (all containers on the runner + an end-to-end order + checks of metric names, dashboards and one trace per
  order), `observability` (Prometheus config and alert-rule unit tests).
- **Every merge to `main`** (`deploy.yml`): CI → the 5 jars the test job built and tested go into multi-arch images
  (amd64 + arm64) on GHCR → SSH to the VM with a key that can only run `scripts/vm/deploy.sh <sha>` → pull, start,
  wait until healthy, reload Prometheus → smoke test over HTTPS. Rollback: `scripts/vm/rollback.sh`.
- Images: one `deploy/Dockerfile`, layered jar, non-root, health check on readiness, heap = 70 % of the container's
  memory limit. Every container has a memory and CPU limit (budget: [decision 011](docs/decisions/011-docker-images.md)).
- Secrets are generated on the VM and never in git. Design: [decision 012](docs/decisions/012-ci-cd.md); runbook:
  [docs/deploy/oracle-vm.md](docs/deploy/oracle-vm.md).

## What I'd do next

Open, in the order I'd do them:
1. **The flash-sale burst**: measure where the seconds go when 200 shoppers order one product, and fix that (candidate:
   reserve in Redis with a Lua script instead of queueing on one database row).
2. **Fix incident 016** (gateway hang after a Redis restart): first a gateway test that restarts Redis under load.
3. **502 instead of 500** when a service dies in the middle of a request (outcome unknown), and a circuit breaker
   per gateway route so requests don't wait 2 s each on a stopped service.
4. More failure modes on purpose: a container killed for memory, thread starvation (and virtual threads), consumer
   lag, a full disk; then 2 replicas of order + catalog, spike and 30-minute soak tests.
5. A security pass (per-account login limit against credential stuffing, dependency and image scans) and OpenAPI
   docs (springdoc).

Everything known to be open, with severity: [docs/todo.md](docs/todo.md).
