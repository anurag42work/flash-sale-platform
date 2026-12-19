package com.flashsale.catalog.inventory;

import com.flashsale.catalog.inventory.InventoryDtos.ReservationResponse;
import com.flashsale.catalog.product.Product;
import com.flashsale.catalog.product.ProductNotFoundException;
import com.flashsale.catalog.product.ProductRepository;
import com.flashsale.common.event.EventEnvelope;
import com.flashsale.common.event.OrderFailed;
import io.micrometer.core.instrument.MeterRegistry;
import java.sql.Timestamp;
import java.time.Clock;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Stock reservation.
 *
 * <p><b>Never oversell (incident 001).</b> Check and change happen in ONE SQL statement, so the database does them
 * atomically: {@code UPDATE ... SET available = available - :qty WHERE ... AND available >= :qty}. Postgres locks the
 * row for the UPDATE and evaluates the WHERE against the latest committed value, so a concurrent buyer either sees
 * enough stock and decrements it, or matches 0 rows and gets 409. Never read the stock, change it in Java and
 * write it back: that was the lost-update bug (see docs/incidents/001-overselling.md).
 *
 * <p><b>Never lose stock (incident 015).</b> Every reservation is a row in {@code reservations}, named by
 * (orderId, productId). Stock moves only together with a status change of that row, in one transaction, and each status
 * change is conditional. So releasing twice, or releasing something that was never reserved, changes nothing.
 *
 * <p>Lock order is always the reservation row first, then the inventory row, and products in ascending id, so these
 * transactions can't deadlock each other.
 */
@Service
public class InventoryService {

    private static final Logger log = LoggerFactory.getLogger(InventoryService.class);

    private final JdbcClient jdbc;
    private final ProductRepository products;
    private final ReservationProperties properties;
    private final MeterRegistry meters;
    private final Clock clock;

    public InventoryService(JdbcClient jdbc, ProductRepository products, ReservationProperties properties,
            MeterRegistry meters, Clock clock) {
        this.jdbc = jdbc;
        this.products = products;
        this.properties = properties;
        this.meters = meters;
        this.clock = clock;
    }

    private record Line(long productId, int quantity) {
    }

    /**
     * Takes the stock and records who holds it. Repeating the call for the same order and product takes nothing more.
     *
     * @throws ReservationClosedException if the reservation was released or expired before this call got here
     */
    @Transactional
    public ReservationResponse reserve(UUID orderId, long productId, int quantity) {
        // Read first only for the 404 and the price snapshot; the stock decision is made by the UPDATE below.
        Product product = products.findByIdAndActiveTrue(productId)
                .orElseThrow(() -> new ProductNotFoundException(productId));

        // The reservation row first: the contended inventory row is then locked only for the last statement. If the
        // stock is not enough, the exception rolls this row back too.
        if (!insertReservation(orderId, productId, quantity, "RESERVED")) {
            return existingReservation(orderId, product);
        }
        int remaining = takeStock(productId, quantity)
                .orElseThrow(() -> new OutOfStockException(productId)); // 0 rows: not enough stock
        return new ReservationResponse(productId, quantity, product.getPrice(), remaining);
    }

    /**
     * Gives a reservation back. Safe without knowing whether the reserve ever committed (a timeout is an unknown
     * outcome): if there is no reservation yet, a RELEASED row is left behind, and a reserve that arrives later finds
     * it and takes nothing. If the reserve is committing right now, the INSERT waits for it and then sees its row.
     *
     * @param quantity only stored in that RELEASED row; the units given back are the ones that were reserved
     * @return units given back, 0 if there was nothing (left) to release
     */
    @Transactional
    public int release(UUID orderId, long productId, int quantity) {
        if (insertReservation(orderId, productId, quantity, "RELEASED")) {
            return 0;
        }
        return releaseExisting(orderId, productId);
    }

    /**
     * The order was saved (order.created): its reservations no longer expire.
     *
     * <p>If the event comes after the TTL (Kafka down for longer than that), the stock was already given back, so it is
     * taken again. If it has been sold meanwhile, the order has no stock: that needs a person, so it is logged as an
     * error and counted (stock_reservations_total{result="late_confirm_out_of_stock"}).
     */
    @Transactional
    public void confirm(UUID orderId) {
        int confirmed = jdbc.sql("""
                        UPDATE reservations SET status = 'CONFIRMED', updated_at = :now
                         WHERE order_id = :order AND status = 'RESERVED'""")
                .param("now", now())
                .param("order", orderId)
                .update();
        countAfterCommit("confirmed", confirmed);

        List<Line> expired = jdbc.sql("""
                        SELECT product_id, quantity FROM reservations
                         WHERE order_id = :order AND status = 'EXPIRED'
                         ORDER BY product_id
                           FOR UPDATE""")
                .param("order", orderId)
                .query(Line.class)
                .list();
        for (Line line : expired) {
            if (takeStock(line.productId(), line.quantity()).isEmpty()) {
                log.error("Order {} was saved after its reservation expired, and product {} has no {} units left",
                        orderId, line.productId(), line.quantity());
                countAfterCommit("late_confirm_out_of_stock", 1);
                continue;
            }
            jdbc.sql("""
                            UPDATE reservations SET status = 'CONFIRMED', updated_at = :now
                             WHERE order_id = :order AND product_id = :product""")
                    .param("now", now())
                    .param("order", orderId)
                    .param("product", line.productId())
                    .update();
            countAfterCommit("late_confirmed", 1);
        }
    }

    /**
     * Saga compensation (step 2.3): give back the stock of an order that failed, exactly once per OrderFailed event.
     * One transaction: claim the eventId in processed_events, then release each item's reservation.
     *
     * <p>Orders saved before incident 015's fix have no reservation row: their units are added back by quantity, and
     * only the processed_events claim protects them from a redelivery.
     *
     * @return false if the event was a duplicate
     */
    @Transactional
    public boolean releaseForFailedOrder(EventEnvelope<OrderFailed> event) {
        int claimed = jdbc.sql("""
                        INSERT INTO processed_events (event_id, event_type) VALUES (:id, :type)
                        ON CONFLICT (event_id) DO NOTHING""")
                .param("id", event.eventId())
                .param("type", event.type())
                .update();
        UUID orderId = event.data().orderId();
        if (claimed == 0) {
            log.info("Duplicate event {} for order {} skipped", event.eventId(), orderId);
            return false;
        }
        for (OrderFailed.Item item : event.data().items()) { // order-service sends them sorted by product id
            if (reservationExists(orderId, item.productId())) {
                releaseExisting(orderId, item.productId());
            } else if (addStock(item.productId(), item.quantity()) == 0) {
                // Products are never deleted, so this means bad data; retrying would not help.
                log.error("Order {}: product {} not found, {} units not released", orderId, item.productId(),
                        item.quantity());
            }
        }
        return true;
    }

    /**
     * Expires the oldest reservation whose TTL has passed and gives its stock back, in its own short transaction.
     * SKIP LOCKED: a reservation being confirmed or released at this moment is left alone.
     *
     * @return false if there was nothing to expire
     */
    @Transactional
    public boolean expireNext() {
        Optional<Line> expired = jdbc.sql("""
                        UPDATE reservations SET status = 'EXPIRED', updated_at = :now
                         WHERE (order_id, product_id) = (
                               SELECT order_id, product_id FROM reservations
                                WHERE status = 'RESERVED' AND expires_at < :now
                                ORDER BY expires_at
                                LIMIT 1
                                  FOR UPDATE SKIP LOCKED)
                        RETURNING product_id, quantity""")
                .param("now", now())
                .query(Line.class)
                .optional();
        expired.ifPresent(line -> {
            addStock(line.productId(), line.quantity());
            countAfterCommit("expired", 1);
        });
        return expired.isPresent();
    }

    /** @return false if this order already has a row for the product (whatever its status) */
    private boolean insertReservation(UUID orderId, long productId, int quantity, String status) {
        return jdbc.sql("""
                        INSERT INTO reservations
                               (order_id, product_id, quantity, status, expires_at, created_at, updated_at)
                        VALUES (:order, :product, :qty, :status, :expires, :now, :now)
                        ON CONFLICT (order_id, product_id) DO NOTHING""")
                .param("order", orderId)
                .param("product", productId)
                .param("qty", quantity)
                .param("status", status)
                .param("expires", Timestamp.from(clock.instant().plus(properties.ttl())))
                .param("now", now())
                .update() == 1;
    }

    /** A repeated reserve: the same answer as the first time if it still holds its stock, otherwise refused. */
    private ReservationResponse existingReservation(UUID orderId, Product product) {
        int quantity = jdbc.sql("""
                        SELECT quantity FROM reservations
                         WHERE order_id = :order AND product_id = :product AND status IN ('RESERVED', 'CONFIRMED')""")
                .param("order", orderId)
                .param("product", product.getId())
                .query(Integer.class)
                .optional()
                .orElseThrow(() -> new ReservationClosedException(orderId, product.getId()));
        int remaining = jdbc.sql("SELECT available FROM inventory WHERE product_id = :id")
                .param("id", product.getId())
                .query(Integer.class)
                .single();
        return new ReservationResponse(product.getId(), quantity, product.getPrice(), remaining);
    }

    private boolean reservationExists(UUID orderId, long productId) {
        return jdbc.sql("SELECT EXISTS (SELECT 1 FROM reservations WHERE order_id = :order AND product_id = :product)")
                .param("order", orderId)
                .param("product", productId)
                .query(Boolean.class)
                .single();
    }

    /** The status condition makes this happen once: a RELEASED or EXPIRED reservation matches 0 rows. */
    private int releaseExisting(UUID orderId, long productId) {
        Optional<Integer> quantity = jdbc.sql("""
                        UPDATE reservations SET status = 'RELEASED', updated_at = :now
                         WHERE order_id = :order AND product_id = :product AND status IN ('RESERVED', 'CONFIRMED')
                        RETURNING quantity""")
                .param("now", now())
                .param("order", orderId)
                .param("product", productId)
                .query(Integer.class)
                .optional();
        quantity.ifPresent(units -> {
            addStock(productId, units);
            countAfterCommit("released", 1);
        });
        return quantity.orElse(0);
    }

    /** @return units left, or empty if there were not enough (nothing changed) */
    private Optional<Integer> takeStock(long productId, int quantity) {
        return jdbc.sql("""
                        UPDATE inventory
                           SET available = available - :qty, updated_at = :now
                         WHERE product_id = :id AND available >= :qty
                        RETURNING available""")
                .param("qty", quantity)
                .param("now", now())
                .param("id", productId)
                .query(Integer.class)
                .optional();
    }

    /** Relative increment: concurrent releases each add their quantity, none is lost. @return rows changed */
    private int addStock(long productId, int quantity) {
        return jdbc.sql("""
                        UPDATE inventory
                           SET available = available + :qty, updated_at = :now
                         WHERE product_id = :id""")
                .param("qty", quantity)
                .param("now", now())
                .param("id", productId)
                .update();
    }

    /** stock_reservations_total{result}: counted only if the transaction really commits. */
    private void countAfterCommit(String result, int reservations) {
        if (reservations == 0) {
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                meters.counter("stock.reservations", "result", result).increment(reservations);
            }
        });
    }

    private Timestamp now() {
        return Timestamp.from(clock.instant());
    }
}
