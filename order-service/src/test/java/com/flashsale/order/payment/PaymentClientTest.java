package com.flashsale.order.payment;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.math.BigDecimal;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestClient;

/** Incident 020, the same gap as CatalogClient: the reconciliation job only skips an order on this one exception. */
class PaymentClientTest {

    @Test
    void bodyAfterTheReadTimeoutIsUnavailable() throws IOException {
        CountDownLatch testOver = new CountDownLatch(1);
        ExecutorService threads = Executors.newCachedThreadPool();
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.setExecutor(threads);
        server.createContext("/internal/payments/", exchange -> {
            try (exchange) {
                exchange.getRequestBody().readAllBytes();
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, 100); // 100 bytes announced, only the first few sent
                exchange.getResponseBody().write("{\"orderId\":".getBytes(StandardCharsets.UTF_8));
                exchange.getResponseBody().flush();
                testOver.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        server.start();
        try {
            PaymentClient client = new PaymentClient(RestClient.builder(), new PaymentProperties(
                    "http://" + server.getAddress().getAddress().getHostAddress() + ":" + server.getAddress().getPort(),
                    Duration.ofSeconds(1), Duration.ofMillis(500)));

            assertThatThrownBy(() -> client.finalStatus(UUID.randomUUID(), BigDecimal.TEN))
                    .isInstanceOf(PaymentServiceUnavailableException.class);
        } finally {
            testOver.countDown();
            server.stop(0);
            threads.shutdownNow();
        }
    }
}
