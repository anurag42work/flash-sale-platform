package com.flashsale.catalog.product;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.flashsale.catalog.product.ProductDtos.ProductResponse;
import com.flashsale.common.web.PageResponse;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.Pageable;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Cache-aside for product reads in Redis (incident 009, decision 020).
 *
 * <ul>
 *   <li><b>List pages</b>: {@code <prefix>:products:v<version>:<page>:<size>:<sort>}. A create or update increments
 *       {@code <prefix>:products:version} after commit, so every page is read under a new key; old pages are never
 *       read again and expire. No key scan, and a reader that loaded old data stores it under the old version.</li>
 *   <li><b>Product</b>: {@code <prefix>:product:<id>}, the product fields only. Stock is NOT cached: the caller reads
 *       it live (stale stock during a flash sale shows "available" for a sold-out product).</li>
 *   <li><b>TTL + jitter</b>: entries cached together (warm-up) must not all expire in the same second.</li>
 *   <li><b>Not found</b>: an unknown or inactive id is remembered as {@link #MISSING} for a short time, so a flood of
 *       requests for ids that don't exist does not reach the database.</li>
 *   <li><b>Single-flight</b>: on a miss only one thread per key loads from the database; the others wait for its
 *       result. In-process: one catalog instance (with several, a Redis lock would be needed, see decision 020).</li>
 *   <li><b>Fail open</b>: any Redis error is counted, logged (at most every 10 s) and the read goes to the database.</li>
 * </ul>
 * Metric: {@code catalog_cache_requests_total{cache="list|product", result="hit|miss|error"}}.
 */
@Component
public class ProductCache {

    private static final Logger log = LoggerFactory.getLogger(ProductCache.class);
    private static final TypeReference<PageResponse<ProductResponse>> PAGE = new TypeReference<>() {
    };
    /** Stored for an id that has no active product. Not valid JSON for a product, so it can't be confused with one. */
    static final String MISSING = "-";
    private static final long WARN_EVERY_MS = 10_000;

    private final StringRedisTemplate redis;
    private final ObjectMapper json;
    private final MeterRegistry meters;
    private final String prefix;
    private final Duration ttl;
    private final Duration jitter;
    private final Duration notFoundTtl;
    /** Loads in progress, per key: the first thread puts its future here, later threads wait on it. */
    private final ConcurrentHashMap<String, CompletableFuture<String>> inFlight = new ConcurrentHashMap<>();
    private final AtomicLong lastWarn = new AtomicLong();

    ProductCache(StringRedisTemplate redis, ObjectMapper json, MeterRegistry meters,
            @Value("${catalog.cache.key-prefix:catalog}") String prefix,
            @Value("${catalog.cache.ttl:60s}") Duration ttl,
            @Value("${catalog.cache.jitter:10s}") Duration jitter,
            @Value("${catalog.cache.not-found-ttl:30s}") Duration notFoundTtl) {
        this.redis = redis;
        this.json = json;
        this.meters = meters;
        this.prefix = prefix;
        this.ttl = ttl;
        this.jitter = jitter;
        this.notFoundTtl = notFoundTtl;
    }

    /** One page of the product list: from Redis, or loaded once with {@code loader} and stored. */
    public PageResponse<ProductResponse> list(Pageable pageable, Supplier<PageResponse<ProductResponse>> loader) {
        String page = pageable.getPageNumber() + ":" + pageable.getPageSize() + ":"
                + pageable.getSort().toString().replace(" ", "");
        String version;
        try {
            version = redis.opsForValue().get(versionKey());
        } catch (RuntimeException e) {
            // Redis down: skip the page lookup too (no second timeout), but still one load per page at a time.
            redisError("list", e);
            return fromJson(loadOnce(prefix + ":products:no-cache:" + page, () -> null, () -> toJson(loader.get())),
                    PAGE);
        }
        String key = prefix + ":products:v" + (version == null ? "0" : version) + ":" + page;
        String cached = read(key, "list");
        if (cached != null) {
            count("list", "hit");
            return fromJson(cached, PAGE);
        }
        count("list", "miss");
        String loaded = loadOnce(key, () -> read(key, "list"), () -> {
            String value = toJson(loader.get());
            write(key, value, withJitter(ttl));
            return value;
        });
        return fromJson(loaded, PAGE);
    }

    /**
     * The product fields of one active product: from Redis, or loaded once with {@code loader} and stored. Empty for
     * an unknown or inactive id (also cached, for a shorter time).
     */
    public Optional<ProductResponse> product(long id, Supplier<Optional<ProductResponse>> loader) {
        String key = productKey(id);
        String cached = read(key, "product");
        if (cached != null) {
            count("product", "hit");
            return parseProduct(cached);
        }
        count("product", "miss");
        String loaded = loadOnce(key, () -> read(key, "product"), () -> {
            Optional<ProductResponse> product = loader.get();
            String value = product.map(this::toJson).orElse(MISSING);
            write(key, value, product.isPresent() ? withJitter(ttl) : notFoundTtl);
            return value;
        });
        return parseProduct(loaded);
    }

    /**
     * A product was created or changed: after the transaction commits, start a new list version and drop the
     * product's entry. Not before the commit: a reader could load the old row again and cache it.
     */
    public void evictAfterCommit(long id) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    evict(id);
                }
            });
        } else {
            evict(id);
        }
    }

    private void evict(long id) {
        try {
            redis.opsForValue().increment(versionKey());
            redis.delete(productKey(id));
        } catch (RuntimeException e) {
            // The old entries stay until their TTL (at most ttl + jitter): stale, but bounded. Logged every time.
            count("evict", "error");
            log.warn("Product cache: could not evict after a change of product {}, stale for up to {}: {}", id,
                    ttl.plus(jitter), e.toString());
        }
    }

    /**
     * Single-flight: the first caller for {@code key} runs {@code load}; callers that arrive while it runs wait for the
     * same result instead of querying the database too. The wait is bounded by the load itself (the database
     * connection wait is 2 s, decision 019).
     *
     * <p>Double check: a caller can miss in Redis just before another thread stores the value, and reach this method
     * just after that thread has left it. Without looking again it would load a second time (seen in CI: 2 loads for
     * 50 requests). The loader stores in Redis before it leaves, so {@code recheck} finds the value.
     */
    private String loadOnce(String key, Supplier<String> recheck, Supplier<String> load) {
        CompletableFuture<String> mine = new CompletableFuture<>();
        CompletableFuture<String> running = inFlight.putIfAbsent(key, mine);
        if (running != null) {
            try {
                return running.join();
            } catch (CompletionException e) {
                throw e.getCause() instanceof RuntimeException cause ? cause : e;
            }
        }
        try {
            String cached = recheck.get();
            String value = cached != null ? cached : load.get();
            mine.complete(value);
            return value;
        } catch (RuntimeException e) {
            mine.completeExceptionally(e); // the waiters get the same error (e.g. 503 when the pool is busy)
            throw e;
        } finally {
            inFlight.remove(key, mine);
        }
    }

    // ---- Redis access: every error is a miss (fail open) ----

    private String read(String key, String cache) {
        try {
            return redis.opsForValue().get(key);
        } catch (RuntimeException e) {
            redisError(cache, e);
            return null;
        }
    }

    private void write(String key, String value, Duration timeToLive) {
        try {
            redis.opsForValue().set(key, value, timeToLive);
        } catch (RuntimeException e) {
            redisError("write", e);
        }
    }

    private void redisError(String cache, RuntimeException e) {
        count(cache, "error");
        long now = System.currentTimeMillis();
        long last = lastWarn.get();
        if (now - last >= WARN_EVERY_MS && lastWarn.compareAndSet(last, now)) {
            log.warn("Product cache: Redis not available, reading from the database: {}", e.toString());
        }
    }

    // ---- helpers ----

    private Duration withJitter(Duration base) {
        long spread = jitter.toMillis();
        return base.plusMillis(ThreadLocalRandom.current().nextLong(-spread, spread + 1));
    }

    private Optional<ProductResponse> parseProduct(String value) {
        return MISSING.equals(value) ? Optional.empty() : Optional.of(fromJson(value, ProductResponse.class));
    }

    private String versionKey() {
        return prefix + ":products:version";
    }

    private String productKey(long id) {
        return prefix + ":product:" + id;
    }

    private void count(String cache, String result) {
        meters.counter("catalog.cache.requests", "cache", cache, "result", result).increment();
    }

    private String toJson(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Product cache: cannot write JSON", e);
        }
    }

    private <T> T fromJson(String value, Class<T> type) {
        try {
            return json.readValue(value, type);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Product cache: cannot read JSON", e);
        }
    }

    private <T> T fromJson(String value, TypeReference<T> type) {
        try {
            return json.readValue(value, type);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Product cache: cannot read JSON", e);
        }
    }
}
