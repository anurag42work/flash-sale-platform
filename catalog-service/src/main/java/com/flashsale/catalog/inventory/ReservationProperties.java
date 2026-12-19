package com.flashsale.catalog.inventory;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * catalog.reservation.* settings (incident 015).
 *
 * @param ttl            a reservation whose order.created has not arrived after this long gives its stock back
 * @param expiryInterval pause between two runs of the expiry job
 * @param expiryBatch    max reservations per run, so one run has a known upper bound
 */
@ConfigurationProperties("catalog.reservation")
public record ReservationProperties(Duration ttl, Duration expiryInterval, int expiryBatch) {

    public ReservationProperties {
        if (ttl == null || ttl.isNegative() || ttl.isZero()) {
            throw new IllegalArgumentException("catalog.reservation.ttl must be > 0, was " + ttl);
        }
        if (expiryBatch < 1) {
            throw new IllegalArgumentException("catalog.reservation.expiry-batch must be >= 1, was " + expiryBatch);
        }
    }
}
