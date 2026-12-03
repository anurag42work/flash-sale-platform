# Decision 020: product cache in Redis (incident 009)

**Status:** accepted (step 4.4, 2026-12-03) · **Scope:** `catalog-service` (`ProductCache`, `ProductService`,
`application.yml`, `pom.xml`), `deploy/compose.yml` (catalog → Redis), tests `ProductCacheIT`,
`ProductCacheRedisDownIT`

## Problem
80 % of the baseline's requests read a product-list page, 10 % a product detail. Every read went to Postgres (page +
`count(*)`, or product + stock), although the answers only change when an admin edits a product. At 200 RPS catalog
borrowed a connection ~145-187 times a second, held it ~44-50 ms (CPU-bound VM), and its 10 connections were the queue
(189-191 waiting, hundreds of 503s after incident 008).

## Choices
| Choice | Why | Alternative → trade-off |
|---|---|---|
| Cache-aside in Redis, written by hand (`ProductCache`, ~200 lines) | Every rule below is visible code that can be explained and tested; Redis is already running (gateway rate limiter) | Spring `@Cacheable(sync = true)` + `RedisCacheManager` → less code, but jitter, the version key, the "not found" marker and fail-open need workarounds hidden behind annotations |
| `spring-boot-starter-data-redis` (Lettuce, `StringRedisTemplate`, JSON via the app's `ObjectMapper`) | Version from the Boot BOM, same client family as the gateway; JSON strings are readable with `redis-cli` | Java serialization → opaque, breaks on class changes. Caffeine (in-process) → no network hop, but each instance has its own copy and its own misses, and a restart empties it |
| List invalidation by **version key**: `catalog:products:version` INCR after commit, pages keyed `…:v<n>:<page>:<size>:<sort>` | One O(1) command per change; no key scan; a reader that loaded old data before the change stores it under the old version, where nobody looks | Delete all page keys (`SCAN` + `DEL`) → O(number of pages) per change, and a reader can re-insert an old page right after the delete |
| Invalidate **after commit** (`TransactionSynchronization.afterCommit`) | Evicting inside the transaction lets a concurrent reader load the not-yet-committed old row and cache it | Evict in the controller after the service returns → same effect, but easy to forget on a new write path |
| Detail caches **product fields only**, stock read live (primary-key lookup) | Stock changes with every order; stale stock in a flash sale shows "available" for a sold-out product | Cache the whole detail for 1-2 s → saves the stock query too, but shows wrong stock exactly when it matters |
| TTL 60 s ± 10 s jitter (`catalog.cache.ttl`, `.jitter`) | Data changes rarely and every change evicts; the TTL bounds staleness if an eviction fails or rows change by SQL. Jitter spreads expiry of pages cached together in a warm-up | No TTL → a missed eviction is stale forever, memory grows. Shorter (5 s) → more misses; without jitter the warm-up pages expire in the same second |
| "Not found" cached 30 s as `-` | A flood of requests for ids that don't exist (cache penetration) reaches the database once per id per 30 s; creating a product with that id evicts it | No null caching → every unknown id is a query. Bloom filter of valid ids → no memory per unknown id, but another structure to keep in sync |
| **Single-flight in-process** (`ConcurrentHashMap<key, CompletableFuture>`) | One catalog instance: on a miss one thread loads, the others wait for its result (stampede on a hot key or a cold start). Waiters get the same exception if the load fails | Redis lock (`SET NX PX`) → works across instances, but waiters must poll, and lock expiry vs a slow load needs handling. Needed **when catalog scales out** |
| Reads without `@Transactional` | A transaction borrows a connection when it begins, so a cache hit would still take one from the pool: the very thing we remove. Each repository call has its own read-only transaction (Spring Data). Side effect, caught by `PoolSaturationIT`: a pool timeout now arrives as `DataAccessResourceFailureException`, so `ApiExceptionHandler` handles that type too (503 only when Hikari's timeout is in the cause chain) | Keep `@Transactional(readOnly = true)` → simpler to read, but the pool load stays |
| **Fail open**: any Redis error = miss, counted, warning at most every 10 s; Redis timeouts 200 ms; Redis health indicator off; compose `depends_on: redis: service_started` | The cache is an optimisation; Redis down must not take the catalog down. A dead Redis short-circuits the list path after the first failed call | Fail closed (503 without Redis) → protects the database from a sudden full load, but makes Redis a hard dependency of the catalog |
| Metric `catalog_cache_requests_total{cache, result}` | Hit rate per cache in Prometheus, errors visible during a Redis outage | Logs only → no rate, no alert |
| Test key prefix `catalog-test-${random.uuid}` | Test contexts share Postgres and Redis; a page cached by one class must not be served to another | `FLUSHALL` before each class → works, but races when contexts overlap |

## Not changed
- `count(*)` and deep `OFFSET`: cheap on their own (1.6 ms / 1.2 ms on the VM, idle) and now run only on a miss.
  Keyset pagination would remove the deep offset but changes the API.
- Redis memory: 64 MB `allkeys-lru`, shared with the rate limiter. The cache needs ~3 MB for all ~500 pages; under
  memory pressure LRU could evict rate-limit buckets (effect: a client briefly gets a fresh bucket). Measured on the
  VM during a 200 RPS run (2026-12-03): 1461 keys, 3.04 MB used (peak 3.14 MB), 0 evicted keys.
- No HTTP caching (`Cache-Control`, `ETag`): the gateway and Nginx don't cache today; would be a separate step.

## Consequences
- After a change, the list and detail are correct on the next read; if the eviction fails (Redis down at that moment),
  they are stale for up to 70 s.
- Rows changed by SQL directly (`scripts/vm/loadtest-seed.sh`) show up after at most 70 s.
- A Redis outage turns the catalog back into the pre-009 load on Postgres (with incident 008's 503s as the guard).
- With more than one catalog instance: each instance single-flights on its own, so up to N loads per key; switch to
  a Redis lock then.
