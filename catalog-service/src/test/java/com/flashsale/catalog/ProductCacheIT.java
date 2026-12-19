package com.flashsale.catalog;

import static org.assertj.core.api.Assertions.assertThat;

import jakarta.persistence.EntityManagerFactory;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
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
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ResponseEntity;
import org.springframework.test.annotation.DirtiesContext;

/**
 * Incident 009: product reads must not hit the database every time.
 *
 * <p>SQL statements are counted with Hibernate's statistics (every repository call in catalog-service goes through
 * Hibernate). Before the fix every read is 1-2 statements, so N reads are N-2N statements. With the cache:
 * <ul>
 *   <li>the same list page read many times: one load (page + count query), then hits;</li>
 *   <li>many requests at once on a key nobody has loaded yet (stampede): still one load;</li>
 *   <li>an unknown product id read again and again: one lookup, then the "not found" answer comes from the cache;</li>
 *   <li>product detail: the product once, the stock live on every read (stale stock in a flash sale is wrong).</li>
 * </ul>
 * Guards (pass before and after): a create or update is visible on the next read, stock is never cached.
 *
 * <p>The Kafka listener is off here: events left on the shared broker by other test classes would add statements
 * while we count.
 */
@Import(TestcontainersConfiguration.class)
@DirtiesContext
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.jpa.properties.hibernate.generate_statistics=true",
        "spring.kafka.listener.auto-startup=false"})
class ProductCacheIT {

    private static final ParameterizedTypeReference<Map<String, Object>> JSON = new ParameterizedTypeReference<>() {
    };
    private static final int READS = 50;
    private static final long UNKNOWN_ID = 999_999_999L;

    @Autowired
    TestRestTemplate rest;

    @Autowired
    EntityManagerFactory entityManagerFactory;

    private Statistics statistics;

    @BeforeEach
    void emptyCacheAndCounter() throws Exception {
        TestcontainersConfiguration.REDIS.execInContainer("redis-cli", "FLUSHALL");
        createProduct("10.00", 5); // at least one product, so every list page below has content
        statistics = entityManagerFactory.unwrap(SessionFactory.class).getStatistics();
        statistics.clear();
    }

    @Test
    void samePageReadManyTimesLoadsFromTheDatabaseOnce() {
        for (int i = 0; i < READS; i++) {
            assertThat(get("/api/products?page=0&size=20").getStatusCode()).isEqualTo(HttpStatus.OK);
        }

        long statements = statistics.getPrepareStatementCount();
        System.out.printf("%n=== INCIDENT 009: same list page x %d -> %d SQL statements (cache: <= 2) ===%n%n",
                READS, statements);
        assertThat(statements).as("one page query + one count query, then cache hits").isLessThanOrEqualTo(2);
    }

    @Test
    void manyRequestsOnAColdKeyLoadFromTheDatabaseOnce() throws Exception {
        String url = "/api/products?page=0&size=7&sort=name,asc"; // a page no other test reads
        CountDownLatch start = new CountDownLatch(1);
        List<HttpStatusCode> statuses = new ArrayList<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(READS)) {
            List<Future<HttpStatusCode>> calls = new ArrayList<>();
            for (int i = 0; i < READS; i++) {
                calls.add(pool.submit(() -> {
                    start.await(); // all requests leave at the same moment
                    return get(url).getStatusCode();
                }));
            }
            start.countDown();
            for (Future<HttpStatusCode> call : calls) {
                statuses.add(call.get());
            }
        }

        long statements = statistics.getPrepareStatementCount();
        System.out.printf("%n=== INCIDENT 009: %d requests at once on a cold page -> %d SQL statements"
                + " (single-flight: <= 2) ===%n%n", READS, statements);
        assertThat(statuses).containsOnly(HttpStatus.OK);
        assertThat(statements).as("one load for all waiting requests, not one per request").isLessThanOrEqualTo(2);
    }

    @Test
    void unknownProductIsLookedUpOnce() {
        int reads = 20;
        for (int i = 0; i < reads; i++) {
            assertThat(get("/api/products/" + UNKNOWN_ID).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        }

        long statements = statistics.getPrepareStatementCount();
        System.out.printf("%n=== INCIDENT 009: unknown product id x %d -> %d SQL statements (null caching: <= 1)"
                + " ===%n%n", reads, statements);
        assertThat(statements).as("one lookup, then the cached 'not found'").isLessThanOrEqualTo(1);
    }

    @Test
    void productDetailLoadsTheProductOnceAndTheStockEveryTime() {
        long id = createProduct("12.00", 10);
        statistics.clear();
        int reads = 20;
        for (int i = 0; i < reads; i++) {
            assertThat(get("/api/products/" + id).getStatusCode()).isEqualTo(HttpStatus.OK);
        }

        long statements = statistics.getPrepareStatementCount();
        System.out.printf("%n=== INCIDENT 009: product detail x %d -> %d SQL statements (cache: <= %d = product"
                + " once + stock each time) ===%n%n", reads, statements, reads + 1);
        assertThat(statements).isLessThanOrEqualTo(reads + 1);
    }

    // ---- guards: correct data after writes (pass before and after the fix) ----

    @Test
    void stockInTheDetailIsAlwaysLive() {
        long id = createProduct("12.00", 10);
        assertThat(get("/api/products/" + id).getBody()).containsEntry("available", 10);

        post("/internal/inventory/" + id + "/reserve",
                Map.of("orderId", UUID.randomUUID(), "quantity", 3), false);

        assertThat(get("/api/products/" + id).getBody()).as("stock right after a reserve")
                .containsEntry("available", 7);
    }

    @Test
    void updatedProductIsVisibleOnTheNextRead() {
        long id = createProduct("12.00", 10);
        String newest = "/api/products?page=0&size=5&sort=id,desc";
        assertThat(get("/api/products/" + id).getBody()).containsEntry("price", 12.00);
        assertThat(names(get(newest))).doesNotContain("Renamed " + id);

        ResponseEntity<Map<String, Object>> put = rest.exchange("/api/products/" + id, HttpMethod.PUT,
                new HttpEntity<>(Map.of("name", "Renamed " + id, "price", 15.00, "active", true), adminHeaders()),
                JSON);

        assertThat(put.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(get("/api/products/" + id).getBody()).containsEntry("name", "Renamed " + id)
                .containsEntry("price", 15.00);
        assertThat(names(get(newest))).contains("Renamed " + id);
    }

    @Test
    void createdProductIsInTheListAtOnce() {
        String newest = "/api/products?page=0&size=5&sort=id,desc";
        get(newest); // cached now (after the fix)

        long id = createProduct("12.00", 1);

        assertThat(ids(get(newest))).contains(id);
    }

    @Test
    void deactivatedProductDisappearsAtOnce() {
        long id = createProduct("12.00", 1);
        String newest = "/api/products?page=0&size=5&sort=id,desc";
        assertThat(ids(get(newest))).contains(id);
        assertThat(get("/api/products/" + id).getStatusCode()).isEqualTo(HttpStatus.OK);

        rest.exchange("/api/products/" + id, HttpMethod.PUT,
                new HttpEntity<>(Map.of("name", "Gone", "price", 12.00, "active", false), adminHeaders()), JSON);

        assertThat(ids(get(newest))).doesNotContain(id);
        assertThat(get("/api/products/" + id).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }

    // ---- helpers ----

    private ResponseEntity<Map<String, Object>> get(String path) {
        return rest.exchange(path, HttpMethod.GET, null, JSON);
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> content(ResponseEntity<Map<String, Object>> page) {
        return (List<Map<String, Object>>) page.getBody().get("content");
    }

    private static List<String> names(ResponseEntity<Map<String, Object>> page) {
        return content(page).stream().map(p -> (String) p.get("name")).toList();
    }

    private static List<Long> ids(ResponseEntity<Map<String, Object>> page) {
        return content(page).stream().map(p -> ((Number) p.get("id")).longValue()).toList();
    }

    private long createProduct(String price, int stock) {
        String sku = "CACHE-" + UUID.randomUUID().toString().substring(0, 8);
        ResponseEntity<Map<String, Object>> response = post("/api/products",
                Map.of("sku", sku, "name", "Product " + sku, "price", Double.valueOf(price), "initialStock", stock),
                true);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        return ((Number) response.getBody().get("id")).longValue();
    }

    private ResponseEntity<Map<String, Object>> post(String path, Object body, boolean asAdmin) {
        HttpHeaders headers = asAdmin ? adminHeaders() : new HttpHeaders();
        return rest.exchange(path, HttpMethod.POST, new HttpEntity<>(body, headers), JSON);
    }

    private static HttpHeaders adminHeaders() {
        HttpHeaders headers = new HttpHeaders();
        headers.set("X-User-Id", UUID.randomUUID().toString());
        headers.set("X-User-Roles", "ADMIN");
        return headers;
    }
}
