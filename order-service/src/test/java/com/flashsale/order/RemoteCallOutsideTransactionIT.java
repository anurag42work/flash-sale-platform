package com.flashsale.order;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Incident 008 guard: no database connection is held while order creation waits on catalog-service over HTTP.
 *
 * <p>Pool of 2 connections that a borrower may wait for at most 500 ms, catalog answering after 1 s, 10 orders at
 * the same time. With the catalog calls outside the transaction (OrderService.create) each order holds a connection
 * for milliseconds, so all 10 are accepted. If the catalog call ran inside the transaction, every order would hold
 * a connection for the whole second: 2 orders at a time, the others give up after 500 ms and fail.
 */
@Import(TestcontainersConfiguration.class)
@DirtiesContext
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.datasource.hikari.maximum-pool-size=2",
        "spring.datasource.hikari.connection-timeout=500"})
class RemoteCallOutsideTransactionIT {

    private static final FakeCatalog CATALOG = new FakeCatalog();
    private static final int ORDERS = 10;
    private static final long CATALOG_DELAY_MS = 1000;

    @DynamicPropertySource
    static void catalog(DynamicPropertyRegistry registry) {
        registry.add("catalog.base-url", CATALOG::baseUrl);
        registry.add("catalog.read-timeout", () -> "3s"); // longer than the 1 s delay: the delay must not time out
    }

    @Autowired
    TestRestTemplate rest;

    @AfterEach
    void resetCatalog() {
        CATALOG.reset();
    }

    @Test
    void slowCatalogDoesNotHoldDatabaseConnections() throws Exception {
        CATALOG.product(1, "10.00", ORDERS);
        CATALOG.delay(CATALOG_DELAY_MS);

        List<HttpStatusCode> statuses = new ArrayList<>();
        long started = System.nanoTime();
        try (ExecutorService pool = Executors.newFixedThreadPool(ORDERS)) {
            List<Future<HttpStatusCode>> calls = new ArrayList<>();
            for (int i = 0; i < ORDERS; i++) {
                calls.add(pool.submit(() -> createOrder(UUID.randomUUID())));
            }
            for (Future<HttpStatusCode> call : calls) {
                statuses.add(call.get());
            }
        }
        long millis = (System.nanoTime() - started) / 1_000_000;

        long accepted = statuses.stream().filter(s -> s.equals(HttpStatus.ACCEPTED)).count();
        System.out.printf("%n=== INCIDENT 008 guard: %d orders, catalog %d ms, pool 2 / wait 500 ms -> %d accepted"
                + " in %d ms, statuses %s ===%n%n", ORDERS, CATALOG_DELAY_MS, accepted, millis, statuses);
        assertThat(statuses).as("every order accepted: no connection held during the catalog call")
                .containsOnly(HttpStatus.ACCEPTED);
        assertThat(CATALOG.stock(1)).isZero();
    }

    private HttpStatusCode createOrder(UUID user) {
        HttpHeaders headers = new HttpHeaders();
        headers.set("X-User-Id", user.toString());
        headers.set("Idempotency-Key", UUID.randomUUID().toString());
        Map<String, Object> body = Map.of("items", List.of(Map.of("productId", 1, "quantity", 1)));
        return rest.exchange("/api/orders", HttpMethod.POST, new HttpEntity<>(body, headers), String.class)
                .getStatusCode();
    }
}
