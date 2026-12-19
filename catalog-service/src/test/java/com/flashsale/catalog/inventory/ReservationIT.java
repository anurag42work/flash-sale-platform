package com.flashsale.catalog.inventory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.flashsale.catalog.TestcontainersConfiguration;
import com.flashsale.common.event.EventEnvelope;
import com.flashsale.common.event.OrderCreated;
import com.flashsale.common.event.OrderFailed;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.annotation.DirtiesContext;

/**
 * Incident 015: the life of a reservation row (RESERVED, CONFIRMED, RELEASED, EXPIRED) against a real Postgres and
 * Kafka. In every case the stock must match the reservations that still hold it. The races are in
 * InventoryConcurrencyIT.
 */
@Import(TestcontainersConfiguration.class)
// Close this context after the class: a cached context keeps its Kafka listeners running and would react to the
// next test class's events on the shared broker.
@DirtiesContext
@SpringBootTest
class ReservationIT {

    private static final Duration DEADLINE = Duration.ofSeconds(30);

    @Autowired
    InventoryService inventory;

    @Autowired
    ReservationExpiryJob expiryJob;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    KafkaTemplate<String, String> kafka;

    @Autowired
    ObjectMapper json;

    private final UUID order = UUID.randomUUID();

    @Test
    void repeatingAReserveTakesTheStockOnce() {
        long product = product(10);

        inventory.reserve(order, product, 3);
        assertThat(inventory.reserve(order, product, 3).remaining()).isEqualTo(7);

        assertThat(available(product)).isEqualTo(7);
    }

    @Test
    void aReserveThatFailsForLackOfStockLeavesNoReservation() {
        long product = product(2);

        assertThatThrownBy(() -> inventory.reserve(order, product, 3)).isInstanceOf(OutOfStockException.class);

        assertThat(jdbc.queryForObject("SELECT count(*) FROM reservations WHERE order_id = ?", Integer.class, order))
                .isZero();
    }

    @Test
    void releasingTwiceGivesTheStockBackOnce() {
        long product = product(10);
        inventory.reserve(order, product, 3);

        assertThat(inventory.release(order, product, 3)).isEqualTo(3);
        assertThat(inventory.release(order, product, 3)).isZero();

        assertThat(available(product)).isEqualTo(10);
    }

    /** The case a plain "add N back" could not handle: it would have created 3 units. */
    @Test
    void aReleaseBeforeTheReserveCreatesNoStockAndStopsTheLateReserve() {
        long product = product(10);

        assertThat(inventory.release(order, product, 3)).isZero();
        assertThatThrownBy(() -> inventory.reserve(order, product, 3)).isInstanceOf(ReservationClosedException.class);

        assertThat(available(product)).isEqualTo(10);
    }

    @Test
    void anUnconfirmedReservationExpiresAndItsStockComesBackOnce() {
        long product = product(10);
        inventory.reserve(order, product, 3);
        expiryJob.run();
        assertThat(available(product)).as("not expired before its TTL").isEqualTo(7);

        passTtl();
        expiryJob.run();
        expiryJob.run();
        inventory.release(order, product, 3); // order-service comes back after all

        assertThat(available(product)).isEqualTo(10);
        assertThat(status(product)).isEqualTo("EXPIRED");
    }

    @Test
    void orderCreatedConfirmsSoTheReservationNoLongerExpires() throws Exception {
        long product = product(10);
        inventory.reserve(order, product, 3);

        publish(OrderCreated.TOPIC, OrderCreated.TYPE, orderCreated(product, 3));
        awaitStatus(product, "CONFIRMED");
        passTtl();
        expiryJob.run();

        assertThat(status(product)).isEqualTo("CONFIRMED");
        assertThat(available(product)).isEqualTo(7);
    }

    @Test
    void orderFailedReleasesAConfirmedReservationOnceEvenAsTwoDifferentEvents() throws Exception {
        long product = product(10);
        inventory.reserve(order, product, 3);
        inventory.confirm(order);
        OrderFailed failed = new OrderFailed(order, "PAYMENT_DECLINED", List.of(new OrderFailed.Item(product, 3)));

        UUID second = publish(OrderFailed.TOPIC, OrderFailed.TYPE, failed);
        awaitProcessed(second);
        second = publish(OrderFailed.TOPIC, OrderFailed.TYPE, failed); // another eventId: processed_events can't help
        awaitProcessed(second);
        inventory.confirm(order); // order.created delivered late: must not bring the reservation back

        assertThat(status(product)).isEqualTo("RELEASED");
        assertThat(available(product)).isEqualTo(10);
    }

    @Test
    void aConfirmAfterTheExpiryTakesTheStockAgain() {
        long product = product(10);
        inventory.reserve(order, product, 3);
        passTtl();
        expiryJob.run();
        assertThat(available(product)).isEqualTo(10);

        inventory.confirm(order);
        inventory.confirm(order); // redelivery

        assertThat(status(product)).isEqualTo("CONFIRMED");
        assertThat(available(product)).isEqualTo(7);
    }

    @Test
    void aConfirmAfterTheExpiryNeverMakesTheStockNegative() {
        long product = product(3);
        inventory.reserve(order, product, 3);
        passTtl();
        expiryJob.run();
        inventory.reserve(UUID.randomUUID(), product, 2); // someone else bought the returned units

        inventory.confirm(order);

        assertThat(status(product)).as("still holds nothing, so a later release gives nothing back").isEqualTo("EXPIRED");
        assertThat(available(product)).isEqualTo(1);
    }

    // ---- helpers ----

    private OrderCreated orderCreated(long product, int quantity) {
        return new OrderCreated(order, UUID.randomUUID(), new BigDecimal("29.97"),
                List.of(new OrderCreated.Item(product, quantity, new BigDecimal("9.99"))));
    }

    private long product(int available) {
        String sku = "SKU-" + UUID.randomUUID().toString().substring(0, 8);
        Long id = jdbc.queryForObject("INSERT INTO products (sku, name, price) VALUES (?, ?, 9.99) RETURNING id",
                Long.class, sku, "Flash " + sku);
        jdbc.update("INSERT INTO inventory (product_id, available) VALUES (?, ?)", id, available);
        return id;
    }

    /** A year ago, so the job takes it first: the reused Postgres can hold expired rows of earlier test runs. */
    private void passTtl() {
        jdbc.update("UPDATE reservations SET expires_at = now() - interval '1 year' WHERE order_id = ?", order);
    }

    private int available(long product) {
        return jdbc.queryForObject("SELECT available FROM inventory WHERE product_id = ?", Integer.class, product);
    }

    private String status(long product) {
        return jdbc.queryForObject("SELECT status FROM reservations WHERE order_id = ? AND product_id = ?", String.class,
                order, product);
    }

    private UUID publish(String topic, String type, Object data) throws Exception {
        UUID eventId = UUID.randomUUID();
        String value = json.writeValueAsString(new EventEnvelope<>(eventId, type, 1, Instant.now(), data));
        kafka.send(topic, order.toString(), value).get(10, TimeUnit.SECONDS);
        return eventId;
    }

    private void awaitStatus(long product, String expected) throws InterruptedException {
        long end = System.nanoTime() + DEADLINE.toNanos();
        while (!expected.equals(status(product))) {
            assertThat(System.nanoTime()).as("status " + expected + " within " + DEADLINE).isLessThan(end);
            Thread.sleep(200);
        }
    }

    private void awaitProcessed(UUID eventId) throws InterruptedException {
        long end = System.nanoTime() + DEADLINE.toNanos();
        while (jdbc.queryForObject("SELECT count(*) FROM processed_events WHERE event_id = ?", Integer.class,
                eventId) == 0) {
            assertThat(System.nanoTime()).as("event processed within " + DEADLINE).isLessThan(end);
            Thread.sleep(200);
        }
    }
}
