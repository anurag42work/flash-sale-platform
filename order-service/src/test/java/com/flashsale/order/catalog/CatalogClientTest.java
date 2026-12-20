package com.flashsale.order.catalog;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestClient;

/**
 * Incident 020: every way a catalog call can fail must end as CatalogUnavailableException (-> 503), also when the
 * answer breaks off half-way. A real HTTP server (JDK), because a mocked client would not show what Spring throws.
 */
class CatalogClientTest {

    private static final String RESERVED = "{\"productId\":1,\"quantity\":1,\"unitPrice\":9.99,\"remaining\":4}";

    private final ExecutorService threads = Executors.newCachedThreadPool();
    /** Opened at the end of a test: the server holds the rest of its answer back until then. */
    private final CountDownLatch testOver = new CountDownLatch(1);
    private HttpServer server;
    private CatalogClient client;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.setExecutor(threads);
        server.start();
        client = new CatalogClient(RestClient.builder(), new CatalogProperties(
                "http://" + server.getAddress().getAddress().getHostAddress() + ":" + server.getAddress().getPort(),
                Duration.ofSeconds(1), Duration.ofMillis(500)));
    }

    @AfterEach
    void stop() {
        testOver.countDown();
        server.stop(0);
        threads.shutdownNow();
    }

    @Test
    void completeAnswerIsAReservation() {
        answer(exchange -> send(exchange, RESERVED, RESERVED.length()));

        assertThat(client.reserve(UUID.randomUUID(), 1, 1).remaining()).isEqualTo(4);
    }

    @Test
    void noAnswerBeforeTheReadTimeoutIsUnavailable() {
        answer(exchange -> awaitTestOver());

        assertThatThrownBy(() -> client.reserve(UUID.randomUUID(), 1, 1))
                .isInstanceOf(CatalogUnavailableException.class);
    }

    /** The VM's case: status and headers arrive in time, the read timeout ends while the body is being read. */
    @Test
    void bodyAfterTheReadTimeoutIsUnavailable() {
        answer(exchange -> {
            send(exchange, RESERVED.substring(0, 10), RESERVED.length());
            awaitTestOver();
        });

        assertThatThrownBy(() -> client.reserve(UUID.randomUUID(), 1, 1))
                .isInstanceOf(CatalogUnavailableException.class);
    }

    private interface Answer {
        void to(HttpExchange exchange) throws IOException;
    }

    private void answer(Answer answer) {
        server.createContext("/internal/inventory/1/reserve", exchange -> {
            try (exchange) {
                exchange.getRequestBody().readAllBytes();
                answer.to(exchange);
            }
        });
    }

    /** Announces {@code length} bytes but sends only {@code part}. */
    private static void send(HttpExchange exchange, String part, int length) throws IOException {
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, length);
        exchange.getResponseBody().write(part.getBytes(StandardCharsets.UTF_8));
        exchange.getResponseBody().flush();
    }

    private void awaitTestOver() {
        try {
            testOver.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
