package com.flashsale.catalog;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.ServerSocket;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.data.redis.RedisConnectionDetails;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.test.annotation.DirtiesContext;

/**
 * Incident 009 guard: the cache is optional. With Redis down, product reads still answer 200 from the database,
 * quickly (short Redis timeouts), and the service stays ready. A cache must never turn into an outage.
 *
 * <p>Redis points at a port where nothing listens: a @Primary RedisConnectionDetails wins over the Testcontainers
 * Redis that TestcontainersConfiguration registers for every other test.
 */
@Import({TestcontainersConfiguration.class, ProductCacheRedisDownIT.DeadRedis.class})
@DirtiesContext
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "spring.kafka.listener.auto-startup=false")
class ProductCacheRedisDownIT {

    /** First request may pay for the failed connect; every later one must stay well under this. */
    private static final long MAX_MILLIS = 1500;

    @TestConfiguration(proxyBeanMethods = false)
    static class DeadRedis {

        @Bean
        @Primary
        RedisConnectionDetails deadRedis() {
            int port = closedPort();
            return new RedisConnectionDetails() {
                @Override
                public Standalone getStandalone() {
                    return Standalone.of("127.0.0.1", port);
                }
            };
        }
    }

    @Autowired
    TestRestTemplate rest;

    @Test
    void productReadsWorkWithoutRedis() {
        long id = createProduct();
        List<Long> millis = new ArrayList<>();

        for (int i = 0; i < 5; i++) {
            long started = System.nanoTime();
            assertThat(rest.getForEntity("/api/products?page=0&size=20", String.class).getStatusCode())
                    .isEqualTo(HttpStatus.OK);
            assertThat(rest.getForEntity("/api/products/" + id, String.class).getStatusCode())
                    .isEqualTo(HttpStatus.OK);
            millis.add((System.nanoTime() - started) / 1_000_000);
        }

        System.out.printf("%n=== INCIDENT 009 (Redis down): list + detail x 5 all 200, ms per pair %s ===%n%n", millis);
        assertThat(millis.subList(1, millis.size())).as("Redis failures must be fast").allMatch(ms -> ms < MAX_MILLIS);
    }

    @Test
    void serviceStaysReadyWithoutRedis() {
        assertThat(rest.getForEntity("/actuator/health/readiness", String.class).getStatusCode())
                .isEqualTo(HttpStatus.OK);
    }

    private long createProduct() {
        HttpHeaders headers = new HttpHeaders();
        headers.set("X-User-Id", UUID.randomUUID().toString());
        headers.set("X-User-Roles", "ADMIN");
        String sku = "NOREDIS-" + UUID.randomUUID().toString().substring(0, 8);
        ResponseEntity<Map> response = rest.exchange("/api/products", HttpMethod.POST, new HttpEntity<>(
                Map.of("sku", sku, "name", "No Redis " + sku, "price", 3.50, "initialStock", 4), headers), Map.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        return ((Number) response.getBody().get("id")).longValue();
    }

    /** A port that was free a moment ago, so nothing (not even a local Redis) answers there. */
    private static int closedPort() {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
