package com.flashsale.order;

import static org.assertj.core.api.Assertions.assertThat;

import com.flashsale.order.order.Order;
import com.flashsale.order.order.OrderRepository;
import jakarta.persistence.EntityManagerFactory;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.context.annotation.Import;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Incident 006: N+1 queries on the order list. One page of orders must cost a fixed number of SQL statements, not one
 * per order on the page. Counted with Hibernate's own statistics (statements Hibernate prepares; the outbox relay and
 * other JdbcClient code are not counted, so background jobs can't disturb the number).
 */
@Import(TestcontainersConfiguration.class)
@DirtiesContext
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "spring.jpa.properties.hibernate.generate_statistics=true")
class OrderListQueryCountIT {

    private static final ParameterizedTypeReference<Map<String, Object>> JSON = new ParameterizedTypeReference<>() {
    };
    private static final int ORDERS = 20;
    /** Page query + count query + one query for the items of the whole page. */
    private static final int MAX_STATEMENTS = 3;

    @Autowired
    TestRestTemplate rest;

    @Autowired
    OrderRepository orders;

    @Autowired
    TransactionTemplate tx;

    @Autowired
    EntityManagerFactory entityManagerFactory;

    UUID user;

    @BeforeEach
    void twentyOrdersWithTwoItemsEach() {
        user = UUID.randomUUID();
        Instant start = Instant.parse("2026-11-01T10:00:00Z");
        tx.executeWithoutResult(status -> {
            for (int i = 0; i < ORDERS; i++) {
                Order order = Order.pending(UUID.randomUUID(), user, start.plusSeconds(i)); // i = 19 is the newest
                order.addItem(100 + i, 1, new BigDecimal("10.00"));
                order.addItem(200 + i, 2, new BigDecimal("2.50"));
                orders.save(order);
            }
        });
    }

    @Test
    void onePageOfOrdersCostsAFixedNumberOfStatements() {
        Statistics statistics = entityManagerFactory.unwrap(SessionFactory.class).getStatistics();
        statistics.clear();

        ResponseEntity<Map<String, Object>> response = listOrders(ORDERS);

        long statements = statistics.getPrepareStatementCount();
        System.out.printf("%n=== INCIDENT 006: GET /api/orders?size=%d -> %d SQL statements (expected <= %d) ===%n%n",
                ORDERS, statements, MAX_STATEMENTS);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(statements).as("SQL statements for one page of %d orders", ORDERS).isLessThanOrEqualTo(MAX_STATEMENTS);
    }

    @Test
    void thePageIsStillCompleteAndNewestFirst() {
        ResponseEntity<Map<String, Object>> response = listOrders(5);

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> content = (List<Map<String, Object>>) response.getBody().get("content");
        assertThat(response.getBody().get("totalElements")).isEqualTo(ORDERS);
        assertThat(content).hasSize(5);
        assertThat(content).extracting(o -> o.get("createdAt")).containsExactly(
                "2026-11-01T10:00:19Z", "2026-11-01T10:00:18Z", "2026-11-01T10:00:17Z", "2026-11-01T10:00:16Z",
                "2026-11-01T10:00:15Z");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> items = (List<Map<String, Object>>) content.get(0).get("items");
        assertThat(items).extracting(i -> i.get("productId")).containsExactlyInAnyOrder(119, 219);
        assertThat(content.get(0).get("totalAmount")).isEqualTo(15.0);
    }

    private ResponseEntity<Map<String, Object>> listOrders(int size) {
        HttpHeaders headers = new HttpHeaders();
        headers.set("X-User-Id", user.toString());
        return rest.exchange("/api/orders?size=" + size, HttpMethod.GET, new HttpEntity<>(headers), JSON);
    }
}
