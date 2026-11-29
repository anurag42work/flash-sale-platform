package com.flashsale.order.reconciliation;

import static org.assertj.core.api.Assertions.assertThat;

import com.flashsale.common.event.OrderCreated;
import com.flashsale.order.TestcontainersConfiguration;
import com.flashsale.order.outbox.OutboxWriter;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Day 2 review, finding 1: order-service has three @Scheduled jobs (outbox relay every 500 ms, reconciliation,
 * idempotency cleanup). A slow reconciliation run (payment-service answering slowly) must not stop the outbox relay:
 * orders created meanwhile still need their OrderCreated published within about a second.
 */
@Import(TestcontainersConfiguration.class)
// Close this context after the class: a cached context keeps its Kafka listeners and outbox relay running and
// would react to the next test class's events on the shared broker.
@DirtiesContext
@SpringBootTest
class SchedulerIsolationIT {

    private static final FakePayments PAYMENTS = new FakePayments();
    private static final int STUCK_ORDERS = 5;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("payment.base-url", PAYMENTS::baseUrl);
        // The real schedule, just fast: first run 1 s after startup.
        registry.add("reconciliation.enabled", () -> "true");
        registry.add("reconciliation.interval", () -> "1s");
        registry.add("reconciliation.stuck-after", () -> "10m");
    }

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    TransactionTemplate tx;

    @Autowired
    OutboxWriter outbox;

    @Test
    void outboxRelayKeepsPublishingWhileAReconciliationRunIsSlow() throws Exception {
        // payment-service answers after 3 s; the client gives up after its 2 s read timeout. 5 stuck orders keep one
        // reconciliation run busy for ~10 s.
        PAYMENTS.delay(3000);
        for (int i = 0; i < STUCK_ORDERS; i++) {
            UUID id = UUID.randomUUID();
            jdbc.update("""
                    INSERT INTO orders (id, user_id, status, total_amount, created_at, updated_at)
                    VALUES (?, ?, 'PENDING', 20.00, now() - interval '1 hour', now())""", id, UUID.randomUUID());
        }
        long waitStart = System.nanoTime();
        while (PAYMENTS.calls() == 0) { // the scheduled run has started and is waiting on payment-service
            assertThat(System.nanoTime() - waitStart).as("reconciliation started").isLessThan(30_000_000_000L);
            Thread.sleep(100);
        }

        UUID eventId = tx.execute(status -> outbox.add(OrderCreated.TOPIC, UUID.randomUUID(), "SchedulerTest", 1,
                Map.of("test", "scheduler")));
        long start = System.nanoTime();
        long publishedAfterMillis = -1;
        while ((System.nanoTime() - start) / 1_000_000 < 15_000) {
            Boolean sent = jdbc.queryForObject("SELECT sent_at IS NOT NULL FROM outbox WHERE id = ?", Boolean.class,
                    eventId);
            if (Boolean.TRUE.equals(sent)) {
                publishedAfterMillis = (System.nanoTime() - start) / 1_000_000;
                break;
            }
            Thread.sleep(50);
        }
        int callsSoFar = PAYMENTS.calls();
        System.out.printf("%n=== REVIEW (scheduler): event published %d ms after insert, while reconciliation was on"
                + " payment call %d of %d ===%n%n", publishedAfterMillis, callsSoFar, STUCK_ORDERS);

        assertThat(publishedAfterMillis).as("published at all within 15 s").isNotNegative();
        assertThat(publishedAfterMillis).as("not stuck behind the reconciliation run").isLessThan(2000);
    }
}
