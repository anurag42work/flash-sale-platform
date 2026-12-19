package com.flashsale.order.order;

import com.flashsale.common.event.OrderCreated;
import com.flashsale.common.web.PageResponse;
import com.flashsale.order.catalog.CatalogClient;
import com.flashsale.order.catalog.CatalogClient.Reservation;
import com.flashsale.order.catalog.OutOfStockException;
import com.flashsale.order.catalog.UnknownProductException;
import com.flashsale.order.order.OrderDtos.CreateOrderRequest;
import com.flashsale.order.order.OrderDtos.OrderLine;
import com.flashsale.order.order.OrderDtos.OrderResponse;
import com.flashsale.order.outbox.OutboxWriter;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class OrderService {

    private static final Logger log = LoggerFactory.getLogger(OrderService.class);

    private final OrderRepository orders;
    private final CatalogClient catalog;
    private final OutboxWriter outbox;
    private final TransactionTemplate tx;
    private final Clock clock;
    private final Counter ordersPlaced;

    public OrderService(OrderRepository orders, CatalogClient catalog, OutboxWriter outbox, TransactionTemplate tx,
            Clock clock, MeterRegistry meters) {
        this.orders = orders;
        this.catalog = catalog;
        this.outbox = outbox;
        this.tx = tx;
        this.clock = clock;
        // Prometheus name: orders_placed_total. Not "orders.created": the Prometheus client drops a trailing
        // _created (an OpenMetrics reserved suffix) and would export orders_total. A replay never reaches here.
        this.ordersPlaced = Counter.builder("orders.placed")
                .description("Orders saved as PENDING (counted after the transaction committed)")
                .register(meters);
    }

    /**
     * Order creation: reserve every item at catalog, then in ONE transaction save the order as PENDING and an
     * outbox row for its OrderCreated event (incident 003). OutboxRelay publishes the event afterwards.
     * The caller gets 202 Accepted: payment happens later, driven by the event.
     *
     * <p>The catalog calls stay outside the transaction on purpose: no DB connection is held while waiting on HTTP.
     *
     * <p>The order id is generated first, so every reservation has a name (orderId + productId) that this service
     * knows even when catalog's answer never arrives (incident 015). Whatever goes wrong before the order is saved,
     * the reservations are released by that name. If this service crashes, or the release fails too, catalog gives the
     * stock back itself: a reservation that no OrderCreated confirms expires after its TTL.
     */
    public OrderResponse create(UUID userId, CreateOrderRequest request) {
        UUID orderId = UUID.randomUUID();
        List<Reservation> reserved = new ArrayList<>();
        List<OrderLine> toRelease = new ArrayList<>(); // lines that hold stock at catalog, or might
        for (OrderLine line : request.items()) {
            try {
                reserved.add(catalog.reserve(orderId, line.productId(), line.quantity()));
                toRelease.add(line);
            } catch (OutOfStockException | UnknownProductException e) {
                releaseAll(orderId, toRelease); // catalog said no: this line took nothing, the earlier ones did
                throw e;
            } catch (RuntimeException e) {
                toRelease.add(line); // no answer is not a "no": catalog may have reserved it, or may do so later
                releaseAll(orderId, toRelease);
                throw e;
            }
        }

        Order order = Order.pending(orderId, userId, clock.instant());
        reserved.forEach(r -> order.addItem(r.productId(), r.quantity(), r.unitPrice()));
        Order saved;
        try {
            saved = tx.execute(status -> {
                Order o = orders.save(order);
                outbox.add(OrderCreated.TOPIC, o.getId(), OrderCreated.TYPE, OrderCreated.VERSION, toEvent(o));
                return o;
            }); // order + outbox row commit together, or neither does
        } catch (RuntimeException e) {
            releaseAll(orderId, toRelease);
            throw e;
        }
        ordersPlaced.increment(); // after the commit: a rolled-back order is never counted
        // One line per order: with traceId (+ correlationId, userId) in the JSON log it leads to the trace (step 4.2).
        log.info("Order {} accepted: PENDING, {} item(s), total {}", saved.getId(), saved.getItems().size(),
                saved.getTotalAmount());
        return OrderResponse.from(saved);
    }

    private static OrderCreated toEvent(Order order) {
        return new OrderCreated(order.getId(), order.getUserId(), order.getTotalAmount(),
                order.getItems().stream()
                        .map(i -> new OrderCreated.Item(i.getProductId(), i.getQuantity(), i.getUnitPrice()))
                        .toList());
    }

    // readOnly transaction: the items are loaded lazily while mapping, which needs an open session.
    @Transactional(readOnly = true)
    public OrderResponse get(UUID userId, UUID orderId) {
        return orders.findByIdAndUserId(orderId, userId)
                .map(OrderResponse::from)
                .orElseThrow(OrderNotFoundException::new);
    }

    /**
     * Three statements for any page size: page, count, and the items of the whole page (incident 006). Without
     * {@code fetchItems} the mapping loaded each order's items lazily, one query per order (N+1).
     */
    @Transactional(readOnly = true)
    public PageResponse<OrderResponse> list(UUID userId, int page, int size) {
        Page<Order> found = orders.findByUserIdOrderByCreatedAtDesc(userId, PageRequest.of(page, size));
        if (found.hasContent()) {
            orders.fetchItems(found.map(Order::getId).getContent());
        }
        Page<OrderResponse> result = found.map(OrderResponse::from);
        return new PageResponse<>(result.getContent(), result.getNumber(), result.getSize(),
                result.getTotalElements(), result.getTotalPages());
    }

    private void releaseAll(UUID orderId, List<OrderLine> lines) {
        for (OrderLine line : lines) {
            try {
                catalog.release(orderId, line.productId(), line.quantity());
            } catch (RuntimeException e) {
                // Not lost, only late: the reservation expires at catalog (catalog.reservation.ttl).
                log.warn("Could not release {} units of product {} for order {}, they come back when the reservation"
                        + " expires: {}", line.quantity(), line.productId(), orderId, e.toString());
            }
        }
    }
}
