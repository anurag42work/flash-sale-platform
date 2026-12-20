# Initial design (approved 2026-11-15, step 1.0)

Source of truth for module layout, schemas and Day 1 dependencies.
Changes after this point go through a Flyway migration and a note here.

## 1. Modules and ports

```
flash-sale-platform/            parent pom (packaging pom), groupId com.flashsale
├── common-lib/                 plain jar, no Boot plugin
├── gateway-service/   :8080    only externally exposed port (later behind Nginx)
├── auth-service/      :8081
├── catalog-service/   :8082
├── order-service/     :8083
└── payment-service/   :8084
deploy/compose.infra.yml        postgres:16.16 :5432 · redis:7.4 :6379 · apache/kafka:3.9.1 (KRaft) :9092
```

Package by feature inside each service, e.g. `com.flashsale.order.{order,idempotency,outbox,config}`.

## 2. Database schemas

Conventions: all timestamps are `timestamptz NOT NULL DEFAULT now()`. One database per service,
one Postgres role per database. No cross-service FKs (different databases); FKs only inside a DB.
"Flyway" = the step that introduces the change, so each migration belongs to its feature or incident.

### auth_db

| Table | Columns / constraints | Indexes | Flyway |
|---|---|---|---|
| users | `id uuid PK`, `email varchar(254) NOT NULL UNIQUE` (normalised to lower case in the app), `password_hash varchar(100) NOT NULL`, `role varchar(16) NOT NULL CHECK (role IN ('USER','ADMIN'))`, `created_at` | unique(email) | V1 |
| refresh_tokens | `id uuid PK`, `user_id uuid NOT NULL FK→users ON DELETE CASCADE`, `token_hash char(64) NOT NULL UNIQUE` (SHA-256 hex), `family_id uuid NOT NULL`, `expires_at timestamptz NOT NULL`, `revoked_at timestamptz NULL`, `replaced_by uuid NULL FK→refresh_tokens`, `created_at`, `CHECK (expires_at > created_at)` | unique(token_hash), (user_id), (family_id) | V1 |

### catalog_db

| Table | Columns / constraints | Indexes | Flyway |
|---|---|---|---|
| products | `id bigint GENERATED ALWAYS AS IDENTITY PK`, `sku varchar(64) NOT NULL UNIQUE`, `name varchar(200) NOT NULL`, `description text`, `price numeric(12,2) NOT NULL CHECK (price > 0)`, `active boolean NOT NULL DEFAULT true`, `created_at`, `updated_at` | unique(sku) | V1 |
| inventory | `product_id bigint PK FK→products ON DELETE RESTRICT`, `available int NOT NULL`, `updated_at` | PK | V1; `CHECK (available >= 0)` in V2 (fix for incident 001, step 1.6) |
| processed_events | same as order_db (idempotent `order.failed` consumer) | PK | V3 (step 2.3) |
| reservations | `order_id uuid`, `product_id bigint` (no FK), `quantity int CHECK (> 0)`, `status` RESERVED/CONFIRMED/RELEASED/EXPIRED (CHECK), `expires_at`, `created_at`, `updated_at` | PK (order_id, product_id); partial (expires_at) WHERE status = 'RESERVED' | V4 (incident 015) |

Inventory is a separate 1:1 table so the hot, frequently updated stock row is isolated from the
product row that is read and cached.

### order_db

| Table | Columns / constraints | Indexes | Flyway |
|---|---|---|---|
| orders | `id uuid PK`, `user_id uuid NOT NULL`, `status varchar(16) NOT NULL CHECK (status IN ('PENDING','CONFIRMED','FAILED'))`, `total_amount numeric(12,2) NOT NULL CHECK (total_amount >= 0)`, `failure_reason varchar(64) NULL`, `created_at`, `updated_at` | none at V1 (see "Deliberate omissions") | V1 |
| order_items | `id bigint GENERATED ALWAYS AS IDENTITY PK`, `order_id uuid NOT NULL FK→orders ON DELETE CASCADE`, `product_id bigint NOT NULL`, `quantity int NOT NULL CHECK (quantity > 0)`, `unit_price numeric(12,2) NOT NULL CHECK (unit_price >= 0)` (price snapshot), `UNIQUE (order_id, product_id)` | unique index also serves lookups by order_id | V1 |
| idempotency_keys | `PRIMARY KEY (user_id uuid, idem_key varchar(64))`, `request_hash char(64) NOT NULL`, `status varchar(16) NOT NULL CHECK (status IN ('IN_PROGRESS','COMPLETED'))`, `response_status int NULL`, `response_body jsonb NULL`, `order_id uuid NULL` (owner of the claim, no FK), `created_at`, `updated_at`, `CHECK (status = 'IN_PROGRESS' OR response_status IS NOT NULL)` | (created_at) for TTL cleanup | V2 (step 1.7), V8 (incident 019) |
| outbox | `id uuid PK` (= eventId), `aggregate_id uuid NOT NULL`, `topic varchar(255) NOT NULL` (added in 2.2), `event_type varchar(64) NOT NULL`, `payload jsonb NOT NULL`, `created_at`, `sent_at timestamptz NULL`, `attempts int NOT NULL DEFAULT 0 CHECK (attempts >= 0)`, `last_error text NULL` | partial `(created_at) WHERE sent_at IS NULL` | Day 2 (step 2.2, V3) |
| processed_events | `event_id uuid PK`, `event_type varchar(64) NOT NULL`, `processed_at` | PK | V4 (step 2.3) |
| job_locks | `name varchar(64) PK`, `locked_until timestamptz NOT NULL`, `locked_by varchar(128) NOT NULL` (lease lock per scheduled job) | PK | V5 (step 2.6) |

Index for the stuck-order reconciliation job (step 2.6, V5): partial `orders (created_at) WHERE status = 'PENDING'` (only unsettled orders, so it stays small).

### payment_db

| Table | Columns / constraints | Indexes | Flyway |
|---|---|---|---|
| payments | `id uuid PK`, `order_id uuid NOT NULL UNIQUE` (one payment per order: last-line duplicate guard), `amount numeric(12,2) NOT NULL CHECK (amount > 0)`, `status varchar(16) NOT NULL CHECK (status IN ('COMPLETED','FAILED'))`, `failure_reason varchar(64) NULL`, `created_at`, `updated_at` | unique(order_id) | V1 |
| processed_events | same as order_db | PK | V1 |
| outbox | same as order_db | partial, as above | V2 (step 2.3) |

### Deliberate omissions (for incident demos, documented so they are honest)

- `orders (user_id, created_at DESC)` is intentionally **not** created. `GET /api/orders` (own orders,
  paginated) will seq-scan as data grows; incident 007 measures it with `EXPLAIN ANALYZE` and adds it
  (done in step 4.4: `idx_orders_user_id_created_at`, V7).
- `CHECK (inventory.available >= 0)` arrives with the incident 001 fix, not in V1.

## 3. Maven dependencies (Day 1)

Parent: `spring-boot-starter-parent` 3.5.x (latest patch, verified at scaffold),
BOM `spring-cloud-dependencies` 2025.0.x. Testcontainers versions managed by Boot.
Plugins: `spring-boot-maven-plugin` (services only), surefire runs `*Test`, failsafe runs `*IT`.

| Module | Main | Test |
|---|---|---|
| common-lib | `spring-web` (optional), `jakarta.validation-api` | none |
| gateway-service | `spring-cloud-starter-gateway-server-webflux`, `spring-boot-starter-oauth2-resource-server`, `spring-boot-starter-actuator` | `spring-boot-starter-test`, `spring-security-test` |
| auth-service | `web`, `security`, `oauth2-resource-server` (Nimbus for `JwtEncoder`/JWKS), `data-jpa`, `validation`, `actuator`, `flyway-core`, `flyway-database-postgresql`, `postgresql` (runtime) | `starter-test`, `spring-security-test`, `spring-boot-testcontainers`, `testcontainers:postgresql`, `testcontainers:junit-jupiter` |
| catalog-service | `web`, `data-jpa`, `validation`, `actuator`, `flyway-core`, `flyway-database-postgresql`, `postgresql` | `starter-test`, Testcontainers (3 above) |
| order-service | same as catalog (`RestClient` is in `spring-web`) | same; `MockRestServiceServer` from spring-test |
| payment-service | `web`, `actuator`, `data-jpa`, `flyway-core`, `flyway-database-postgresql`, `postgresql` (skeleton) | `starter-test`, Testcontainers (3 above) |

Scaffold (step 1.1) adds only what the skeletons use; security/oauth2 and validation arrive with
steps 1.2–1.4. Resolved versions: Boot 3.5.16, Spring Cloud 2025.0.3, Maven 3.9.16 (wrapper 3.3.4).

Not added until needed: Redis (Day 2 rate limiting / Day 4 cache), Kafka + Resilience4j (Day 2),
Micrometer Prometheus + tracing (Day 4).

## 4. Decisions

| # | Decision | Chosen | Alternative | Trade-off |
|---|---|---|---|---|
| 1 | Spring Boot line | 3.5.x (per CLAUDE.md) | Boot 4.x | 3.x has more references; 3.5 OSS support has likely ended (verify), Boot 4 upgrade is a later backlog item |
| 2 | ID types | UUID for users/orders/payments/events; bigint for products | bigint everywhere | UUIDs are not enumerable (BOLA) and can be generated before insert; bigint is smaller/faster |
| 3 | Money | `numeric(12,2)` + `BigDecimal` | `long` cents | Readable API vs simpler arithmetic |
| 4 | Identity in catalog/order | Trust `X-User-Id` / `X-User-Roles` set by the gateway (internal network only) | Re-validate JWT per service | Less config/memory vs defence in depth |
| 5 | Roles | Single `role` column | `user_roles` table | Multi-role not needed |
| 6 | Index for incident 007 | Omit `orders(user_id, created_at)` deliberately | Add now | Keeps a real, measurable incident. **Added in step 4.4** (V7, decision 018) |
| 7 | Migrations | One per feature/incident | All in V1 | Each fix is visible as a migration |
| 8 | Tests | failsafe for `*IT` (containers), surefire for unit | Everything in surefire | Fast `./mvnw test` locally vs one plugin |
| 9 | Gateway test downstream | JDK `com.sun.net.httpserver.HttpServer` | WireMock | No new library vs nicer API |
| 10 | DB users | One Postgres role per service DB | Shared superuser | Ownership isolation vs fewer env vars |
| 11 | Kafka image | `apache/kafka:3.9.1` (official, arm64, KRaft; 3.9.2 amd64 image was broken on 2026-11-15) | `bitnami/kafka` | Bitnami images are no longer freely maintained |
| 12 | Stock change under concurrency (incident 001) | Atomic conditional `UPDATE ... WHERE available >= :qty RETURNING available`; `Inventory` has no setter | Optimistic `@Version` + retry, or `SELECT ... FOR UPDATE` | One statement, no retry storm on a hot row vs the rule must fit in a WHERE. Full comparison: `docs/decisions/001-stock-concurrency.md` |
| 13 | SQL for atomic statements | Spring `JdbcClient` (in spring-jdbc, already on the classpath) for `UPDATE ... RETURNING` / `INSERT ... ON CONFLICT` | JPA `@Modifying @Query` | Returns the new value in one round trip and supports Postgres-specific SQL vs a second data-access style next to JPA |
| 14 | Idempotency claim (incident 002) | `INSERT ... ON CONFLICT DO NOTHING` on `PK (user_id, idem_key)`, each statement in its own short transaction (no tx around the catalog calls) | Catch the duplicate-key exception, or `SELECT ... FOR UPDATE` first | No exception handling inside a transaction vs Postgres-specific SQL. FOR UPDATE can't lock a row that doesn't exist yet Full comparison: `docs/decisions/002-idempotency.md` |
| 15 | Idempotency on failure | Delete the key when the order fails, so the client can retry with the same key | Store the error response (like Stripe) | Retry can succeed after a restock vs a failed request may run twice (safe: failures release their stock) |
| 16 | Request hash | SHA-256 of the parsed request turned back into JSON | Hash of the raw body bytes | Whitespace/field order don't matter vs depends on Jackson output staying stable |
| 17 | Replay response | Stored status + body + same `Location`, plus header `Idempotent-Replayed: true` | Return 200 or 409 on a replay | The client sees exactly what the first call returned vs one extra non-standard header |
| 18 | Create order response (step 2.1) | `202 Accepted` + body + `Location`; order stays PENDING until payment (async) | `201 Created` | Honest about async processing vs Day 1 clients checking 201 must change. `docs/decisions/003-dual-write.md` |
| 19 | Event format on Kafka (step 2.1) | JSON string value (Boot's `StringSerializer` + Jackson), key = orderId, topic declared via `NewTopic` (3 partitions) | Spring Kafka `JsonSerializer` with type headers; broker auto-create | Same JSON the outbox will store (2.2), no Java class names in headers vs manual `writeValueAsString` |
| 20 | Dual write (incident 003) | Transactional outbox + `FOR UPDATE SKIP LOCKED` polling relay (500 ms, batch 100), order + outbox row in one `TransactionTemplate` | Debezium CDC; event-first | Simple, fits the small VM vs poll delay and DB polling. `docs/decisions/003-dual-write.md` |
| 21 | Outbox relay locking | Hold the row locks for the batch while waiting for Kafka acks; stop the batch at the first failure | Lease column (`locked_until`) and send outside a transaction; skip failed rows | Simple and keeps per-order order vs one connection held during sends and head-of-line blocking on a row that can never be sent |
| 22 | Event envelope | `EventEnvelope<T>` in common-lib: eventId (= outbox id), type, version, occurredAt, data | Bare event + Kafka headers for the metadata | Self-contained JSON consumers can dedupe and version on vs a little repetition per message |
| 23 | Producer | `acks=all`, `enable.idempotence=true`, `delivery.timeout.ms` 10 s, relay waits up to 15 s | Defaults (2 min delivery timeout) | Failed sends show up quickly and are retried by the relay vs more retries under a slow broker |
| 24 | Stock release on a failed order (step 2.3) | `order.failed` event via order-service outbox; catalog consumes it with `processed_events` | Order-service calls catalog `/release` over HTTP | Release happens once and survives crashes vs catalog needs Kafka and stock returns a moment later. `docs/decisions/004-saga-stock-release.md` |
| 25 | Consumers | Ack the offset after the DB commit (`manual_immediate`, auto-commit off) + `processed_events` claim in the same transaction | Auto-commit offsets | At-least-once + dedupe vs at-most-once (events can be lost) |
| 26 | Payment provider call | Outside the DB transaction, idempotency key = orderId (mock remembers the first result) | Inside the transaction | No connection held during a slow call vs a duplicate can reach the provider (the key makes it harmless) |
| 27 | Order status change | `UPDATE ... WHERE status = 'PENDING'` (saga, later reconciliation) | JPA `@Version` | Only legal transitions, one statement vs bypasses the JPA entity |
| 28 | Test isolation with one shared Kafka | Random consumer group per test context + `@DirtiesContext` on every IT | Shared group, cached contexts | No cross-test consumption vs a fresh context per IT class |
| 29 | Consumer errors (incident 004) | `DefaultErrorHandler`, exponential backoff 3 attempts (0 / 1 s / 2 s), then `<topic>.DLT` (same partition, error headers) | `@RetryableTopic` non-blocking retry topics | Keeps per-order ordering vs the partition waits up to ~3 s during retries. `docs/decisions/005-dead-letter-topics.md` |
| 30 | Bad data | Jackson parse errors + `InvalidEventException` (listener validation) are not retried | Retry everything | Healthy messages are not delayed vs every listener must validate what it relies on |
| 31 | Shared error policy | `common-lib` `KafkaErrorHandling`, spring-kafka as an optional dependency | Copy the config into 3 services | One policy vs common-lib now knows about Kafka |
| 32 | DLT list/replay | `scripts/dlt.sh` (Kafka CLI in the broker container) | ADMIN HTTP endpoint | No new attack surface vs checked by hand, not by an automated test |
| 33 | Provider protection (incident 005) | Resilience4j (`resilience4j-spring-boot3` 2.2.0, Spring Cloud BOM): Retry > CircuitBreaker > TimeLimiter > ThreadPoolBulkhead, programmatic in `ResilientPaymentGateway` | `@CircuitBreaker`/`@Retry` annotations; Spring Cloud CircuitBreaker | Visible order, unit-testable without AOP vs more code. `docs/decisions/006-provider-resilience.md` |
| 34 | Provider fallback | Payment FAILED `PROVIDER_UNAVAILABLE` → order FAILED → stock released | Pause the consumer while the circuit is open | Fast decision, stock back on sale vs customers lose orders during provider trouble; timeout ≠ not charged (reconciliation todo) |
| 35 | Payment consumer | concurrency 3 (= partitions), `max-poll-records` 10 | 1 thread, 500 records | No head-of-line wait across partitions, worst poll ≪ `max.poll.interval.ms` vs more threads |
| 36 | Stuck-order reconciliation (step 2.6) | `@Scheduled` job in order-service: PENDING > 10 min → `POST /internal/payments/{id}/expire` → confirm / fail via the saga's conditional transitions | Re-publish `OrderCreated`; read-only status endpoint | Settles every case and stops late charges vs one more internal endpoint. `docs/decisions/007-stuck-order-reconciliation.md` |
| 37 | Job lock | Lease row in `job_locks` (`INSERT ... ON CONFLICT DO UPDATE ... WHERE locked_until < now()`), DB clock | ShedLock; advisory lock; SKIP LOCKED on orders | No library, no open transaction, self-healing vs our own code. Correctness comes from conditional updates, not the lock |
| 38 | "No payment" for a stuck order | payment-service records FAILED `EXPIRED` (UNIQUE order_id) and skips charging orders that already have a payment row | Just fail the order | No charge for a cancelled order vs a remaining race for a charge in flight (todo: PROCESSING row) |
| 39 | Rate limiting (step 2.7) | Spring Cloud Gateway `RequestRateLimiter` (Redis token bucket, Lua), limits per route in application.yml | Fixed / sliding window; in-memory per instance | Bursts OK, smooth rate, shared across instances vs needs Redis. `docs/decisions/008-rate-limiting.md` |
| 40 | Rate-limit key | `<route>:user:<sub>` with a JWT, else `<route>:ip:<TCP peer>`; `X-Forwarded-For` not trusted | IP only; trust X-Forwarded-For | Fair per user, not spoofable vs NAT users share an anonymous bucket |
| 41 | Redis down | Fail open (stock behaviour), 500 ms timeouts, Redis health check off | Fail closed | Redis outage ≠ shop outage vs no brute-force limit meanwhile |
| 42 | 429 response | ProblemDetail + `Retry-After` (requested tokens / refill rate) via a response-wrapping global filter | Stock empty 429 | Same error format as the rest of the API vs one small extra filter |
| 43 | Images (step 2.8) | One `deploy/Dockerfile` (`ARG SERVICE`): temurin 21 JDK + `./mvnw` (+ unzip) with a BuildKit `~/.m2` cache → `eclipse-temurin:21-jre-alpine`, non-root, `MaxRAMPercentage=70` | One Dockerfile per service; maven image | One place to fix, multi-arch vs no per-service tuning yet. `docs/decisions/009-vm-deployment.md` |
| 44 | Running on the VM | `deploy/compose.yml`: everything on one network, only the gateway published on 127.0.0.1:8080, `mem_limit` per container, readiness healthchecks + `depends_on: service_healthy` | Publish every service; no limits | Nothing internal reachable, predictable memory vs SSH tunnel until Nginx (Day 3) |
| 45 | VM secrets | Generated on the first deploy into `/opt/flashsale/.env` and `/opt/flashsale/keys` (600/700), never changed afterwards; compose `${VAR:?}` | Typed by hand; a secrets manager | Strong, never in git vs no rotation story yet |
| 46 | order-service scheduler (Day 2 review) | `spring.task.scheduling.pool.size: 3` (one thread per job) | Default 1 thread; a scheduler per job; @Async | A slow reconciliation can't stall the outbox (10.2 s → 0.6 s measured) vs a shared pool. `docs/decisions/010-day2-review.md` |
| 47 | Gateway timeouts (Day 2 review) | connect 2 s, response 15 s for every route; 504 on timeout | No timeout; per-route values | A hung service can't hold requests vs one value for fast and slow routes |
| 48 | Event versions (Day 2 review) | Consumers reject a version newer than they know (→ DLT); additive changes keep the version, breaking ones bump it | Tolerant reader | Visible, replayable vs consumers must be updated first |
| 49 | Images (step 3.1) | Layered jar, build stage on `$BUILDPLATFORM` + no `RUN` in the runtime stage (multi-arch without QEMU), `HEALTHCHECK` in the image, `21-jre-alpine`, uid 10001 | Fat jar; QEMU builds; healthcheck only in compose | ~0.3 MB instead of ~79 MB per code deploy, fast arm64 builds vs a slightly longer Dockerfile. `docs/decisions/011-docker-images.md` |
| 50 | CPU limits (step 3.1) | `cpus` cap 1.5 per JVM/Postgres, Kafka 1.0, Redis 0.5 (sum > 2 on purpose) | No caps | One container can never take both cores (SSH stays usable) vs a little peak throughput |
| 51 | Client IP behind Nginx (step 3.1) | Nginx overwrites `X-Forwarded-For`, clears `Forwarded`; gateway `server.forward-headers-strategy: native` | `XForwardedRemoteAddressResolver.maxTrustedIndex(1)` in the key resolver | Config only vs safe only while the gateway port is loopback-only |
| 52 | Kafka topics (step 3.1) | `auto.create.topics.enable=false`; every topic + DLT is a `NewTopic` bean | Broker auto-create | A typo fails loudly vs a consumer must wait until the producer has created the topic |
| 53 | Pipeline (step 3.2) | `deploy.yml` on push to main calls `ci.yml` (`workflow_call`), then publish, then deploy | `workflow_run` after CI | One run per push, the deployed commit is the tested one vs a reusable-workflow file || 54 | CI coverage (step 3.2) | `test` (mvn verify) + `stack` (8 containers, fresh volumes, e2e, Kafka group check) | Unit/IT tests only | Runtime-image and compose bugs caught before deploy vs ~10 extra CI minutes || 55 | Registry (step 3.2) | GHCR, public packages, tag = git sha (+ latest), pushed with `GITHUB_TOKEN` | Private packages + PAT on the VM; semver tags | No long-lived token vs anyone can pull the (secret-free) images || 56 | Deploy transport (step 3.2) | Plain `ssh` with a CI-only key, `restrict,command=deploy.sh`, pinned host key | appleboy/ssh-action; normal key; pull agent | A leaked key can only redeploy a commit vs one key line to manage || 57 | Rollback (step 3.2) | Manual `rollback.sh [sha]` (previous images kept on the VM) | Automatic rollback on unhealthy | Failures stay visible vs some minutes of downtime |
| 58 | Live smoke test (step 3.3) | `loadtest/smoke.js`: 1 user, register → login → existing product with stock → order + same-key retry → poll; CONFIRMED or FAILED pass; checks/http_req_failed thresholds only | Admin creates a product; latency threshold now | Needs no privileged secret, no made-up numbers vs depends on a product with stock existing. `docs/decisions/013-smoke-test.md` |
| 59 | Metrics (step 4.1) | Micrometer `/actuator/prometheus` on the app port; 5 custom metrics counted after the commit; tag values from a fixed list | Separate management port; count inside the transaction | No health-check/Nginx/CI changes, numbers match the DB vs a routing mistake could expose metrics. `docs/decisions/014-metrics.md` |
| 60 | Metric name (step 4.1) | `orders_placed_total` | `orders_created_total` (plan) | The Prometheus client drops the `_created` suffix (`orders_total`) vs the plan's wording |
| 61 | Monitoring (step 4.1) | Prometheus pull, one job per service, 15 s, 7 d / 1 GB; 5 alert rules with promtool unit tests; no Alertmanager | Push; Alertmanager | Dead service = `up == 0`, nothing extra to run vs no notifications |
| 62 | Dashboards (step 4.1) | Grafana provisioned from JSON in git, `/grafana/` behind Nginx basic auth + Grafana login, 384m | Dashboards built in the UI; Grafana login only | Reproducible + reviewable, Grafana login page not public vs slower to tweak, two passwords |
| 63 | Deploy (step 4.1) | `compose.obs.yml` added per checked-out commit (`compose_with`), health wait 600 s, CI `obs-check` | Everything in compose.yml | Rollback to pre-4.1 commits still works, real label names checked in CI vs one more file |
| 64 | Tracing (step 4.2) | Micrometer Tracing + Brave → Zipkin, W3C `traceparent`, sampling from env (1.0, 0.1 under load) | OpenTelemetry bridge + OTLP collector | Boot-native, no collector container vs the vendor-neutral standard |
| 65 | Trace across the outbox (step 4.2) | `outbox.trace_headers` (order V6, payment V3), relay continues the stored trace | Trace id inside the event payload | Payload stays a business contract vs no schema change |
| 66 | Log correlation (step 4.2) | Baggage `correlationId` + `userId` set only by the gateway (client trace headers stripped), MDC, ECS JSON logs in compose | MDC filter per service from `X-User-Id` | Values cross Kafka and the outbox vs simpler, but they stop at the first event |
| 67 | Trace storage (step 4.2) | `zipkin-slim` in-memory, newest 50 000 spans, heap 192m, mem 448m (measured), viewed in Grafana | Zipkin + Elasticsearch/Cassandra | Fits the free VM, lost on restart vs durable history (several GB) |
| 68 | Load tests (step 4.3) | k6 open model (arrival rate) from the laptop, 200 users with JWT, 80/10/10 mix, thresholds per request type; login/register limits raised by env only for the test window; SQL seed of 10 000 `LOAD-` products | Allow-list for the k6 IP, closed model (fixed VUs) | Limiter stays in the path, no bypass code vs weaker login protection during the window |
| 69 | Connection pool (incident 008) | Pool 10, wait max 2 s, then 503 + `Retry-After: 1` (`SERVICE_BUSY`); leak detection 10 s (order + catalog). Decision 019 | Bigger pool (30); Hikari default 30 s wait | Bounded waits, overload visible as 503 vs more errors in bursts |
| 70 | Kafka listeners on a busy DB (incident 008) | `SQLTransientConnectionException` retried every 2 s for up to 5 min before the DLT (common-lib) | Separate pool for listeners; default 3 attempts | No manual DLT replays after an overload vs a partition delayed up to 5 min |
| 71 | Product cache (incident 009) | Hand-written cache-aside in Redis: list pages under a version key (INCR after commit), product fields only (stock live), TTL 60 s ± 10 s, "not found" 30 s, in-process single-flight, fail open. Decision 020 | `@Cacheable` + `RedisCacheManager`; Caffeine in-process; cache the whole detail | Every rule visible and tested, DB load only on a miss vs ~200 lines of own code, stale for up to 70 s if an eviction fails |
| 72 | Flash-sale + volume tests (step 5.1) | One VU per shopper, common start time as barrier, sign-up spread at 10/s, every 10th shopper resends the same request after the reply; new `FLASH-` product per run; invariants checked in SQL per database + Kafka lag/DLT after the run; `volume.js` reuses `baseline.js` at 200 RPS × 10 min. Decision 021 | Users registered in `setup()`; concurrent duplicates; one product reset per run; cross-database query via `dblink` | Burst size and timing measured, clear pass/fail vs sign-up time grows with the shopper count and the burst size is limited by the laptop |
| 73 | Failure drills (step 5.2) | One script per drill on the live VM under 100 RPS (Redis stop, Kafka stop, slow provider, `docker kill` order-service, Postgres restart); undo in a trap; status every 5 s from psql; recovery = all healthy + no outbox row unsent > 10 s; orders to one drill product so stock conservation is exact. Decision 022 | `docker compose restart` as the crash; admin endpoint for provider latency; 200 RPS | Real crash, nothing left behind, exact stock check vs some users get errors during a drill |
| 74 | Temporarily unavailable dependency (incident 017) | 503 + Retry-After, not 500: gateway `WebExceptionHandler` for `ConnectException`/`UnknownHostException` (Retry-After 5); services check the root JDBC exception in the catch-all (SQLState 08 / 57P01-03 / Hikari "Connection is closed") via common-lib `DatabaseErrors` (Retry-After 1). Decision 023 | Spring Cloud CircuitBreaker per route; match on wrapper exception types | Correct status for clients, retries and SLOs with ~100 lines vs still a 2 s connect wait per request while a service is down |
| 75 | Where deploy images get their jar | The jars the CI test job built and tested (artifact → `gh run download` → `JAR_FROM=jar-prebuilt`, named context `jars`); default `jar-maven` unchanged for laptop, CI stack, VM. Decision 011 section 10 | Persist the BuildKit Maven cache between runners; a Maven mirror | No Maven Central in the publish jobs, deployed jar = tested jar vs two build paths in one Dockerfile |
| 76 | Logs in Grafana (step C1) | Loki (single binary, 3 days) + Grafana Alloy reading containers via the Docker socket; labels only service, container, level; traceId/correlationId stay in the JSON; links log ↔ trace (Zipkin). Decision 024 | Elasticsearch; Promtail (EOL); log files instead of the socket; traceId as a label | Logs, metrics and traces in one Grafana on a small VM vs a root-equivalent socket mount and slower full-text search |
| 77 | Stock reservations (incident 015) | A row per reservation named (order id, product id) with a status; release by that name; confirmed by `order.created`, else expired after 15 min. Decision 025 | Longer read timeout; release by quantity; confirm over HTTP | A timeout or crash can't lose stock vs one more INSERT per reserve, and an order event later than the TTL has to take its stock again |
| 78 | Idempotency key left IN_PROGRESS (incident 019) | The key is COMPLETED in the order's transaction; a retry takes over a key unfinished for > 1 min by writing its own order id on it; the old owner then can't save. Decision 002 section 7 | Only take over old keys; one transaction around everything | No blocked key and never a second order vs the order code has to store the key's response in its transaction |
