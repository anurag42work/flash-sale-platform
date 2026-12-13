package com.flashsale.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.ServerSocket;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.reactive.server.EntityExchangeResult;
import org.springframework.test.web.reactive.server.WebTestClient;

/**
 * Incident 017 (failure drill 4: order-service killed → 443 × 500 at the gateway). A service that can't be reached
 * is a temporary outage, not a gateway bug: the client must get 503 + Retry-After, not 500.
 * No Docker: catalog points at a closed port (connection refused), auth at a host name that never resolves
 * (RFC 6761 ".invalid": what a stopped container's name looks like to Docker's DNS). Redis at a closed port too, so
 * the rate limiter fails open at once.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class GatewayDownstreamUnavailableTest {

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        int closed = closedPort();
        registry.add("CATALOG_URL", () -> "http://127.0.0.1:" + closed);
        registry.add("AUTH_URL", () -> "http://auth-service.invalid:8081");
        registry.add("spring.data.redis.host", () -> "127.0.0.1");
        registry.add("spring.data.redis.port", () -> closed);
    }

    @Autowired
    WebTestClient client;

    @Test
    void connectionRefusedGets503WithRetryAfter() {
        EntityExchangeResult<String> result = client.get().uri("/api/products").exchange()
                .expectBody(String.class).returnResult();
        print("connection refused", result);

        assertUnavailable(result, "/api/products");
    }

    @Test
    void unknownHostGets503WithRetryAfter() {
        EntityExchangeResult<String> result = client.post().uri("/api/auth/login")
                .contentType(MediaType.APPLICATION_JSON).bodyValue("{}").exchange()
                .expectBody(String.class).returnResult();
        print("unknown host", result);

        assertUnavailable(result, "/api/auth/login");
    }

    private static void assertUnavailable(EntityExchangeResult<String> result, String path) {
        assertThat(result.getStatus().value()).isEqualTo(503);
        assertThat(result.getResponseHeaders().getFirst(HttpHeaders.RETRY_AFTER)).isEqualTo("5");
        assertThat(result.getResponseHeaders().getContentType()).isEqualTo(MediaType.APPLICATION_PROBLEM_JSON);
        assertThat(result.getResponseBody())
                .contains("\"status\":503")
                .contains("\"instance\":\"" + path + "\"")
                .doesNotContain("127.0.0.1").doesNotContain(".invalid"); // no internal addresses for the client
    }

    private static void print(String what, EntityExchangeResult<String> result) {
        System.out.printf("%n=== INCIDENT 017 (gateway, %s): HTTP %d, Retry-After %s, body %s ===%n%n", what,
                result.getStatus().value(), result.getResponseHeaders().getFirst(HttpHeaders.RETRY_AFTER),
                result.getResponseBody());
    }

    /** A port that was free a moment ago, so nothing answers there. */
    private static int closedPort() {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
