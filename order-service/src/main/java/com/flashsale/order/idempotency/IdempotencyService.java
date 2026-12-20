package com.flashsale.order.idempotency;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

/**
 * Creates at most one order per (user, Idempotency-Key) and replays the stored response on retries.
 *
 * <p>Flow (incidents 002 and 019):
 * <ol>
 *   <li>Claim: {@code INSERT ... ON CONFLICT DO NOTHING} with a new order id. The primary key lets exactly one request
 *       win, even when 20 identical requests arrive at once. The claim commits immediately, so the others see it.</li>
 *   <li>Winner: runs the action, which stores the response as COMPLETED <b>in the same transaction as the order</b>.
 *       So an IN_PROGRESS key never has an order. If the action fails, the key is deleted and the client can retry
 *       with the same key (the failed order already gave its stock back).</li>
 *   <li>Others: same key + different body → 422; still IN_PROGRESS → 409; COMPLETED → replay.</li>
 *   <li>A key IN_PROGRESS for longer than {@code abandoned-after} was left behind (crash, no DB connection): the retry
 *       takes it over with its own order id. If the first request is still alive after all, it finds another order id
 *       on the key when it wants to save, and saves nothing.</li>
 * </ol>
 *
 * <p>No transaction around the whole flow: it would keep a DB connection busy during the catalog HTTP calls and hide
 * the claim from concurrent requests.
 */
@Service
public class IdempotencyService {

    private static final Logger log = LoggerFactory.getLogger(IdempotencyService.class);

    /** Letters, digits, '-' and '_', at most 64 (fits a UUID and the column). */
    private static final Pattern VALID_KEY = Pattern.compile("[A-Za-z0-9_-]{1,64}");

    private final JdbcClient jdbc;
    private final ObjectMapper json;
    private final IdempotencyProperties properties;
    private final Clock clock;
    private final Counter replays;

    public IdempotencyService(JdbcClient jdbc, ObjectMapper json, IdempotencyProperties properties, Clock clock,
            MeterRegistry meters) {
        this.jdbc = jdbc;
        this.json = json;
        this.properties = properties;
        this.clock = clock;
        // Prometheus name: idempotency_replays_total. A rising rate means clients retry a lot (timeouts?).
        this.replays = Counter.builder("idempotency.replays")
                .description("Retries answered with the stored response instead of running the action again")
                .register(meters);
    }

    public record Result<T>(int status, T body, boolean replayed) {
    }

    /** The work behind a key. It must save the order under {@code orderId}. */
    @FunctionalInterface
    public interface Action<T> {

        /**
         * @param storeResponse call it inside the transaction that saves the order: both are saved, or neither. It
         *                      throws {@link IdempotencyKeyInProgressException} when another request took the key over
         */
        T run(UUID orderId, Consumer<T> storeResponse);
    }

    /** Throws 400 when the header is missing or malformed. */
    public static String requireKey(String key) {
        if (key == null || !VALID_KEY.matcher(key).matches()) {
            throw new InvalidIdempotencyKeyException();
        }
        return key;
    }

    public <T> Result<T> execute(UUID userId, String key, Object request, Class<T> responseType, int successStatus,
            Action<T> action) {
        String requestHash = sha256(toJson(request));
        UUID orderId = UUID.randomUUID();

        if (!claim(userId, key, requestHash, orderId) && !takeOver(userId, key, requestHash, orderId)) {
            return replay(userId, key, requestHash, responseType);
        }

        try {
            T body = action.run(orderId, response -> complete(userId, key, orderId, successStatus, toJson(response)));
            return new Result<>(successStatus, body, false);
        } catch (RuntimeException e) {
            release(userId, key, orderId);
            throw e;
        }
    }

    private boolean claim(UUID userId, String key, String requestHash, UUID orderId) {
        int inserted = jdbc.sql("""
                        INSERT INTO idempotency_keys
                               (user_id, idem_key, request_hash, status, order_id, created_at, updated_at)
                        VALUES (:user, :key, :hash, 'IN_PROGRESS', :orderId, :now, :now)
                        ON CONFLICT (user_id, idem_key) DO NOTHING""")
                .param("user", userId)
                .param("key", key)
                .param("hash", requestHash)
                .param("orderId", orderId)
                .param("now", Timestamp.from(clock.instant()))
                .update();
        return inserted == 1;
    }

    /**
     * One conditional UPDATE, so of two retries only one wins: the second waits for the row, then sees a fresh
     * updated_at and changes nothing. order_id IS NULL = a key from before incident 019's fix: it may have an order.
     */
    private boolean takeOver(UUID userId, String key, String requestHash, UUID orderId) {
        Instant now = clock.instant();
        int updated = jdbc.sql("""
                        UPDATE idempotency_keys
                           SET order_id = :orderId, created_at = :now, updated_at = :now
                         WHERE user_id = :user AND idem_key = :key AND request_hash = :hash
                           AND status = 'IN_PROGRESS' AND order_id IS NOT NULL AND updated_at < :cutoff""")
                .param("orderId", orderId)
                .param("now", Timestamp.from(now))
                .param("user", userId)
                .param("key", key)
                .param("hash", requestHash)
                .param("cutoff", Timestamp.from(now.minus(properties.abandonedAfter())))
                .update();
        if (updated == 1) {
            log.warn("Took over an idempotency key that was IN_PROGRESS for more than {}, new order id {}",
                    properties.abandonedAfter(), orderId);
        }
        return updated == 1;
    }

    private <T> Result<T> replay(UUID userId, String key, String requestHash, Class<T> responseType) {
        Optional<StoredKey> stored = jdbc.sql("""
                        SELECT request_hash, status, response_status, response_body::text AS response_body
                          FROM idempotency_keys
                         WHERE user_id = :user AND idem_key = :key""")
                .param("user", userId)
                .param("key", key)
                .query(StoredKey.class)
                .optional();

        // Gone: the first request failed and released the key just now. Ask the client to retry.
        StoredKey row = stored.orElseThrow(IdempotencyKeyInProgressException::new);
        if (!row.requestHash().equals(requestHash)) {
            throw new IdempotencyKeyReusedException();
        }
        if (!"COMPLETED".equals(row.status())) {
            throw new IdempotencyKeyInProgressException();
        }
        replays.increment(); // only real replays: 409 (in progress) and 422 (other body) are not counted
        return new Result<>(row.responseStatus(), fromJson(row.responseBody(), responseType), true);
    }

    /** Runs in the order's transaction. 0 rows = the key has another owner now: throwing rolls the order back. */
    private void complete(UUID userId, String key, UUID orderId, int status, String body) {
        int updated = jdbc.sql("""
                        UPDATE idempotency_keys
                           SET status = 'COMPLETED', response_status = :status,
                               response_body = CAST(:body AS jsonb), updated_at = :now
                         WHERE user_id = :user AND idem_key = :key AND order_id = :orderId
                           AND status = 'IN_PROGRESS'""")
                .param("status", status)
                .param("body", body)
                .param("now", Timestamp.from(clock.instant()))
                .param("user", userId)
                .param("key", key)
                .param("orderId", orderId)
                .update();
        if (updated == 0) {
            log.warn("Order {} is not saved: another request took over its idempotency key", orderId);
            throw new IdempotencyKeyInProgressException();
        }
    }

    /** Deletes only this request's own unfinished key: never a COMPLETED one, never one that was taken over. */
    private void release(UUID userId, String key, UUID orderId) {
        try {
            jdbc.sql("""
                            DELETE FROM idempotency_keys
                             WHERE user_id = :user AND idem_key = :key AND order_id = :orderId
                               AND status = 'IN_PROGRESS'""")
                    .param("user", userId)
                    .param("key", key)
                    .param("orderId", orderId)
                    .update();
        } catch (RuntimeException e) {
            // Must not hide the error that made the order fail. A retry can take the key over after abandoned-after.
            log.warn("Could not delete the idempotency key of failed order {}: {}", orderId, e.toString());
        }
    }

    private record StoredKey(String requestHash, String status, Integer responseStatus, String responseBody) {
    }

    // ---- helpers ----

    /** The parsed request turned back into JSON: whitespace/field order of the raw body don't change the hash. */
    private String toJson(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Cannot serialize " + value.getClass().getSimpleName(), e);
        }
    }

    private <T> T fromJson(String value, Class<T> type) {
        try {
            return json.readValue(value, type);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Stored response is not a valid " + type.getSimpleName(), e);
        }
    }

    private static String sha256(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is always available in the JDK", e);
        }
    }
}
