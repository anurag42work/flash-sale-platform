package com.flashsale.payment.outbox;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Gauge outbox_pending: outbox rows not published to Kafka yet. Near 0 when the relay keeps up; a rising line means
 * Kafka is down or the relay is too slow, and the events (payments, stock releases) are waiting.
 *
 * <p>The count runs when Prometheus scrapes (every 15 s), not on a timer: no scheduler thread, and the value is never
 * older than the scrape. It is cheap: the partial index idx_outbox_unsent holds only the unsent rows.
 */
@Component
class OutboxMetrics {

    private static final Logger log = LoggerFactory.getLogger(OutboxMetrics.class);

    private final JdbcClient jdbc;

    OutboxMetrics(JdbcClient jdbc, MeterRegistry meters) {
        this.jdbc = jdbc;
        Gauge.builder("outbox.pending", this, OutboxMetrics::countPending)
                .description("Outbox rows waiting to be published to Kafka")
                .register(meters);
    }

    double countPending() {
        try {
            Long pending = jdbc.sql("SELECT count(*) FROM outbox WHERE sent_at IS NULL").query(Long.class).single();
            return pending;
        } catch (RuntimeException e) {
            // Database down: report "no value" (NaN), not 0, which would look like "all published".
            log.warn("outbox_pending: count failed: {}", e.toString());
            return Double.NaN;
        }
    }
}
