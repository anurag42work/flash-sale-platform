# Flash-Sale Order Platform

Spring Boot microservices project: a flash-sale order system built to reproduce and fix real
production problems (overselling, duplicate orders, dual writes, slow queries, cascading failures).
Every fix is proven with a test, with before/after numbers.

Work in progress. Design: [docs/design.md](docs/design.md). Open items: [docs/todo.md](docs/todo.md).

## Modules

| Module | Port | Database | Role |
|---|---|---|---|
| gateway-service | 8080 | none (Redis for rate limits) | Single entry point: JWT check (JWKS), routing, identity headers, correlation id, rate limiting |
| auth-service | 8081 | auth_db | Register/login, RS256 access tokens, rotating refresh tokens, JWKS |
| catalog-service | 8082 | catalog_db | Products and stock (atomic reservation); releases stock on `order.failed` |
| order-service | 8083 | order_db | Orders, Idempotency-Key, reserves stock at catalog, outbox, order side of the payment saga, stuck-order reconciliation job |
| payment-service | 8084 | payment_db | Consumes `order.created`, charges a mock provider (latency, decline and error rate set by env) through Resilience4j, publishes the result via its outbox |
| common-lib | none | none | Shared header names, the page response, event records and the event envelope |

Stack: Java 21, Spring Boot 3.5, Spring Cloud 2025.0, PostgreSQL 16 + Flyway, Redis 7, Kafka 3.9 (KRaft).

## Incidents reproduced and fixed

| # | Problem | Proof | Fix | Write-up |
|---|---|---|---|---|
| 001 | Overselling under concurrent reservations | 200 buyers, 50 in stock → 200 sold | Atomic conditional `UPDATE ... WHERE available >= :qty`, `CHECK (available >= 0)` | [incident](docs/incidents/001-overselling.md), [decision](docs/decisions/001-stock-concurrency.md) |
| 002 | Duplicate orders on client retry | Same request twice → 2 orders, stock taken twice | Required `Idempotency-Key`, stored response replayed | [incident](docs/incidents/002-duplicate-orders.md), [decision](docs/decisions/002-idempotency.md) |
| 003 | Dual write: order saved, event lost | Kafka send fails after the DB commit → order PENDING, 0 events | Transactional outbox: order + event row in one transaction, `SKIP LOCKED` relay publishes (Kafka paused → all 5 events delivered 690 ms after unpause) | [incident](docs/incidents/003-dual-write.md), [decision](docs/decisions/003-dual-write.md) |
| 004 | Poison message / failing event dropped | Default handler: 10 instant attempts, then skipped. Bad JSON and an 8 s DB outage both lost, 0 on any DLT | Backoff (3 attempts) then `<topic>.DLT`; bad data straight to the DLT; `scripts/dlt.sh` lists and replays | [incident](docs/incidents/004-poison-message.md), [decision](docs/decisions/005-dead-letter-topics.md) |
| 005 | Slow payment provider | Provider 5000 ms, 50 orders: 5 decided, 45 PENDING after 30 s | Resilience4j timeout 2 s, retry with jitter, circuit breaker (failure + slow-call rate), thread-pool bulkhead; fallback FAILED `PROVIDER_UNAVAILABLE` (stock released): 50 of 50 decided in 5.9–6.3 s (2 runs) | [incident](docs/incidents/005-slow-payment.md), [decision](docs/decisions/006-provider-resilience.md) |

## Order flow (async saga over Kafka)

`POST /api/orders` answers **202 Accepted** as soon as the order is saved as PENDING. Payment happens afterwards,
driven by events, and the order ends **CONFIRMED** or **FAILED** (with its stock given back). Checked end to end on
the VM (`scripts/vm/e2e-flow.sh`, 2026-11-29: CONFIRMED in ~1 s).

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

**When something goes wrong**

| Problem | What happens | Where |
|---|---|---|
| Kafka down while ordering | Orders still get 202; events wait in the outbox and go out when Kafka is back | [incident 003](docs/incidents/003-dual-write.md) |
| The same event delivered twice | Every consumer records the eventId in `processed_events` in the same transaction as its change, and acks the offset only after the commit (at-least-once delivery, each event applied once) | [decision 004](docs/decisions/004-saga-stock-release.md) |
| A message that can't be processed | Retried 3 times (1 s, then 2 s apart), then parked on `<topic>.DLT`; bad data (broken JSON, invalid fields, unknown event version) goes there at once | [incident 004](docs/incidents/004-poison-message.md) |
| Payment provider slow or down | 2 s timeout, retries with backoff, circuit breaker; the payment ends FAILED `PROVIDER_UNAVAILABLE` and the stock is released | [incident 005](docs/incidents/005-slow-payment.md) |
| An order's payment event never arrives | Every 60 s a job settles orders PENDING for more than 10 min with payment-service's answer (one instance at a time) | [decision 007](docs/decisions/007-stuck-order-reconciliation.md) |

Status changes only happen from PENDING, so late or repeated events can't move an order twice.

Inspect and replay dead-letter topics (Git Bash with the local infra; on the VM add
`COMPOSE_FILE=deploy/compose.yml ENV_FILE=/opt/flashsale/.env`):

```bash
scripts/dlt.sh topics                               # DLT topics and message counts
scripts/dlt.sh list order.created.DLT               # partition, offset, key, value
scripts/dlt.sh show order.created.DLT 0 5           # one message with its error headers
scripts/dlt.sh replay order.created.DLT 0 5         # publish it again to order.created (after fixing the cause)
scripts/dlt.sh replay-all order.created.DLT         # everything not replayed before
```

## Server (Oracle Cloud VM)

The full stack runs on an Oracle Cloud Always Free ARM VM (Ubuntu 24.04, 2 OCPU / 12 GB). Setting it up from scratch:
[docs/deploy/oracle-vm.md](docs/deploy/oracle-vm.md) with `scripts/vm/bootstrap.sh` (system, SSH hardening, Docker, firewall,
Nginx + Let's Encrypt, app folder, checks).

**CI/CD (GitHub Actions).**
- Every pull request runs `.github/workflows/ci.yml`:
  - `test`: `./mvnw verify`, all modules, Testcontainers
  - `stack`: all 8 containers + Prometheus/Grafana/Zipkin on the runner, the end-to-end flow, then the observability
    check (metric names, dashboards, one trace per order)
  - `observability (promtool)`: Prometheus config and alert-rule unit tests
- Every push to `main` runs `deploy.yml`: CI → multi-arch images to
  `ghcr.io/<owner>/flashsale/<service>:<git-sha>` → SSH to the VM with a key that can only run
  `scripts/vm/deploy.sh <sha>` → smoke test over HTTPS.
- Setup and rollback: [runbook section 12](docs/deploy/oracle-vm.md); design:
  [decision 012](docs/decisions/012-ci-cd.md).

On the VM, as `ubuntu`:
```bash
bash /opt/flashsale/src/scripts/vm/rollback.sh        # back to the previous deploy (or: rollback.sh <sha>)
bash /opt/flashsale/src/scripts/vm/e2e-flow.sh        # register, login, order, wait for the payment decision
bash /opt/flashsale/src/scripts/vm/manual-deploy.sh   # fallback without GitHub: build on the VM, start, wait
```
`deploy/compose.yml` runs Postgres, Redis, Kafka and the 5 services with a memory and CPU limit each. Only the
gateway is published, on the VM's `127.0.0.1:8080`, and Nginx proxies `https://<domain>/api/` to it
(`deploy/nginx/flashsale.conf`, `sudo bash scripts/vm/bootstrap.sh proxy <domain>`). Images come from one
`deploy/Dockerfile`:
- multi-arch, built with `docker buildx build --platform linux/amd64,linux/arm64 ...`
- layered jar, non-root, a `HEALTHCHECK` on readiness, heap = 70 % of the container limit

Secrets are generated on the VM into `/opt/flashsale/.env` and `/opt/flashsale/keys` and are never in git. See
[decision 009](docs/decisions/009-vm-deployment.md) and [decision 011](docs/decisions/011-docker-images.md)
(memory budget table).

## Observability: Prometheus + Grafana + Zipkin

`deploy/compose.obs.yml` runs next to the app stack (same compose project):
- **Prometheus** scrapes `/actuator/prometheus` of the 5 services every 15 s, keeps 7 days (max 1 GB) and evaluates
  5 alert rules: error rate > 2 %, p95 > 500 ms, consumer lag > 1000, circuit breaker open, service down.
  The rules have unit tests (`deploy/prometheus/tests/alerts-test.yml`, `promtool test rules` in CI).
- **Grafana** at `https://<domain>/grafana/` (Nginx basic auth, then Grafana's login) with 5 dashboards provisioned
  from `deploy/grafana/dashboards/`: service overview (rate, errors, p50/p95/p99 per endpoint), JVM + Hikari pool,
  Kafka lag + outbox, Resilience4j, business.
- Our own metrics: `orders_placed_total`, `orders_failed_total{reason}`, `stock_reserve_total{result}`,
  `idempotency_replays_total`, `outbox_pending`. They are counted only after the database commit.
- CI's `stack` job checks the real metric and label names the alerts and dashboards use (`stack.sh obs-check`).

Setup on the VM: [runbook section 13](docs/deploy/oracle-vm.md). Design: [decision 014](docs/decisions/014-metrics.md).

![The 5 provisioned dashboards in the folder "Flash sale"](docs/img/grafana-dashboards.png)
![Dashboard 2 on the VM: heap vs max, non-heap, GC, CPU, threads, Hikari pool per service](docs/img/grafana-jvm-hikari.png)

**Tracing and logs (step 4.2).** One order is one trace from the gateway to payment and back, also across the
transactional outbox: the outbox row stores the trace (`traceparent` + baggage) and the relay continues it, so Kafka
carries it on. The gateway starts every trace, ignores trace headers sent by clients and sets the baggage
`correlationId` + `userId`; every service log line (JSON, Elastic Common Schema) carries `traceId`, `spanId`,
`correlationId` and `userId`. Traces go to **Zipkin** (in-memory, newest 50 000 spans, measured memory limit) and are
viewed in Grafana (Explore → Zipkin). CI checks that the e2e order is one trace with spans of all 4 services.
How to find one slow order starting from a log line: [runbook section 14](docs/deploy/oracle-vm.md). Design:
[decision 015](docs/decisions/015-tracing-logs.md).

![One order as one trace in Grafana: gateway, order, catalog, outbox, Kafka, payment, back to order (16 spans)](docs/img/trace-waterfall.png)

## Smoke test of the live system (k6)

One user goes through the whole flow once:
1. register and log in
2. find a product with stock
3. order with an `Idempotency-Key`, then send the same request again (it must return the same order)
4. wait until payment has decided

```powershell
k6 run -e BASE_URL=https://<your-domain> loadtest/smoke.js
```
- Every check must pass, otherwise k6 exits with code 99. CONFIRMED and FAILED both count (the mock provider
  declines ~10 %).
- Each run leaves 1 user and 1 order. If no product has stock, run `scripts/vm/e2e-flow.sh` on the VM.
- Design and the first measured run: [decision 013](docs/decisions/013-smoke-test.md).

## Baseline load test (k6, step 4.3)

`loadtest/baseline.js` from the laptop against the live VM (2 OCPU / 12 GB): 200 users, 80 % product list, 10 % product
detail, 10 % orders, open model, 1 min ramp + 5 min hold. Measured 2026-11-30 ([all numbers and the setup](docs/performance.md)):

| Target | Achieved | p50 / p95 / p99 | Errors | Result |
|---|---|---|---|---|
| 50 RPS | 50.0 | 45 / 75 / 137 ms | 0 % | passed |
| 100 RPS | 100.0 | 42 / 59 / 111 ms | 0 % | passed (repeated: p95 61 ms) |
| 200 RPS | 185.2 | 1120 / 3302 / 4842 ms | 0.32 % (orders 3.23 %) | failed: VM CPU 98 %, catalog's DB pool queue up to ~7 s |

The system holds 100 RPS with a lot of room and breaks before 200. Day 4 step 4.4 fixes bottlenecks one at a time and
re-runs the same test. How to run it: [runbook section 15](docs/deploy/oracle-vm.md). Design: [decision 016](docs/decisions/016-load-tests.md).

## Run locally

Requirements: JDK 21, Docker. Maven isn't needed (the `./mvnw` wrapper downloads it).
On Windows, run these in Git Bash (in PowerShell, use `.\mvnw.cmd` instead of `./mvnw`).

```bash
# 1. Once: secrets and JWT signing keys (.env and keys/ are git-ignored)
cp .env.example .env                 # then change every password
scripts/gen-dev-keys.sh

# 2. Infrastructure: Postgres, Redis, Kafka (about 1.4 GB of memory in total)
docker compose -f deploy/compose.infra.yml up -d
docker compose -f deploy/compose.infra.yml ps        # wait until all are "healthy"

# 3. One service per terminal, with a small JVM (-Xmx256m)
scripts/run-local.sh catalog
curl http://localhost:8082/actuator/health            # {"status":"UP",...}
```

`run-local.sh` loads `.env`, uses the `dev` profile (catalog seeds **10,000 products with 100 units each**
on an empty database) and listens on **127.0.0.1 only**. catalog and order trust the identity headers set
by the gateway, and `/internal/**` has no auth, so those services must never be reachable from the network.

Each JVM uses about 200–250 MB. On a small laptop, run 1–2 services at a time for everyday work.
The full flow through the gateway (auth, catalog, order, gateway) also runs on an 8 GB laptop if other
apps are closed (4 JVMs used about 190–245 MB each). Start them one at a time and wait until each
`/actuator/health` is `UP` before starting the next, so only one Maven build runs at a time.

The Postgres init script runs only when the data volume is empty. If you change passwords in `.env`
later, recreate the volume: `docker compose -f deploy/compose.infra.yml down -v`.

## End-to-end flow through the gateway

Clients only talk to the gateway (port 8080). Start auth, catalog, order and gateway (one terminal each), then
(checked end to end on the laptop on 2026-11-23):

```bash
# Register and log in
curl -s -X POST localhost:8080/api/auth/register -H 'Content-Type: application/json' \
  -d '{"email":"alice@example.com","password":"password123"}'                 # 201
TOKEN=$(curl -s -X POST localhost:8080/api/auth/login -H 'Content-Type: application/json' \
  -d '{"email":"alice@example.com","password":"password123"}' | sed 's/.*"accessToken":"\([^"]*\)".*/\1/')

# Browse products (public)
curl -s 'localhost:8080/api/products?page=0&size=5&sort=price,desc'
curl -s localhost:8080/api/products/42                                        # includes "available"

# Order: one new Idempotency-Key per purchase, reused on every retry of that purchase
KEY=$(cat /proc/sys/kernel/random/uuid 2>/dev/null || powershell -c "[guid]::NewGuid()")
curl -si -X POST localhost:8080/api/orders -H "Authorization: Bearer $TOKEN" \
  -H 'Content-Type: application/json' -H "Idempotency-Key: $KEY" \
  -d '{"items":[{"productId":42,"quantity":3},{"productId":43,"quantity":1}]}'   # 202 Accepted, PENDING (publishes OrderCreated to Kafka)
# Send the same command again: same order id, header "Idempotent-Replayed: true", stock not taken twice.

curl -s localhost:8080/api/orders -H "Authorization: Bearer $TOKEN"           # own orders, newest first
```

Without the gateway (e.g. only catalog + order running), call the service port directly and send the
identity header yourself: `-H 'X-User-Id: 11111111-2222-3333-4444-555555555555'` (port 8083 for orders).

## API

All errors are RFC 7807 `application/problem+json`: `400` lists invalid fields under `errors`, and an
unexpected `500` never contains internal details.

### Gateway (8080)

| Path | Routed to | Token needed |
|---|---|---|
| `/api/auth/**` | auth-service | no |
| `GET /api/products/**` | catalog-service | no |
| other `/api/products/**` | catalog-service | yes (ADMIN checked by catalog) |
| `/api/orders/**` | order-service | yes |
| anything else (including `/internal/**`) | nothing | denied (401) |

The gateway checks the JWT with auth-service's public key (signature, expiry, issuer), removes any
`X-User-Id` / `X-User-Roles` the client sent, sets them from the token, and adds `X-Correlation-Id`.
Paths with traversal tricks (`..`, `%2e`, `%2f`, `;`) are rejected with 400.

**Rate limits** (Redis token bucket, per user with a token, otherwise per client IP; values in the gateway's
`application.yml`). Over the limit → `429` ProblemDetail with `Retry-After`:

| Route | Limit |
|---|---|
| `POST /api/auth/login` | 5 at once, then 1 per 12 s, per IP |
| `POST /api/orders` | 5 at once, then 2 per second, per user |
| other auth routes | 10 at once, then 5 per second |
| products, other order routes | 40 at once, then 20 per second |

If Redis is down, requests are not limited (fail open), so the shop keeps working. See
[decision 008](docs/decisions/008-rate-limiting.md).

### auth-service

| Endpoint | Result |
|---|---|
| `POST /api/auth/register` | 201 user; 400 invalid input (password 8–72 characters and at most 72 bytes); 409 email taken |
| `POST /api/auth/login` | 200 `accessToken` (RS256 JWT, 15 min) + `refreshToken`; 401 wrong email or password |
| `POST /api/auth/refresh` | 200 new token pair (rotation); 401 invalid/expired/reused token (reuse revokes the session) |
| `POST /api/auth/logout` | 204, the session's refresh tokens are revoked |
| `GET /.well-known/jwks.json` | public signing key (JWKS) |

### catalog-service

| Endpoint | Result |
|---|---|
| `GET /api/products` | public; `page`, `size` (max 100), `sort` = `id`/`name`/`price` + `,asc`/`,desc` |
| `GET /api/products/{id}` | public, with current stock; 404 if missing or inactive |
| `POST /api/products`, `PUT /api/products/{id}` | ADMIN only; 401 without user, 403 without role, 409 duplicate SKU |
| `POST /internal/inventory/{id}/reserve` | service-to-service; atomic, 409 `OUT_OF_STOCK` when not enough |
| `POST /internal/inventory/{id}/release` | service-to-service; gives stock back |

### order-service

| Endpoint | Result |
|---|---|
| `POST /api/orders` | **`Idempotency-Key` required** (1–64 of `A-Z a-z 0-9 - _`). 202 Accepted: PENDING order with price snapshot (an `OrderCreated` event goes to Kafka topic `order.created`). Retry with the same key → same 202 + `Idempotent-Replayed: true`. 400 missing key, 409 `OUT_OF_STOCK`, 409 `IDEMPOTENCY_KEY_IN_PROGRESS`, 422 unknown product, 422 `IDEMPOTENCY_KEY_REUSED` (same key, other body), 503 catalog down or slow |
| `GET /api/orders/{id}` | own order only (someone else's → 404). `status`: PENDING, then CONFIRMED or FAILED once payment (async) has decided |
| `GET /api/orders` | own orders, newest first, paged |

Background job: every 60 s, orders PENDING for more than 10 min (`RECONCILIATION_STUCK_AFTER`) are settled with
payment-service's answer. One instance at a time (lease lock in `job_locks`).

### payment-service

| Endpoint | Result |
|---|---|
| `POST /internal/payments/{orderId}/expire` | service-to-service, body `{"amount": 20.00}`. Returns the order's payment (`status`, `reason`); if there is none, records `FAILED` / `EXPIRED` first, so the order can't be charged later. Safe to repeat. 400 ProblemDetail for a bad amount or id |

## Test

```bash
./mvnw -pl order-service -am verify     # one module: unit tests + Testcontainers ITs
./mvnw clean verify                     # everything (CI, or when the laptop is free)

# One integration test class only (e.g. the overselling proof):
./mvnw -pl catalog-service -am verify -Dtest=NoSuchTest -Dsurefire.failIfNoSpecifiedTests=false \
  -Dfailsafe.failIfNoSpecifiedTests=false -Dit.test=InventoryConcurrencyIT
```
In PowerShell, put each `-D...` argument in quotes.

- `*Test` classes run with Surefire (no Docker).
- `*IT` classes run with Failsafe and start a real Postgres (and one shared Kafka) via Testcontainers, so Docker must be running.
- Optional, for faster local runs: add `testcontainers.reuse.enable=true` to `~/.testcontainers.properties`
  to keep the test Postgres container between runs.
