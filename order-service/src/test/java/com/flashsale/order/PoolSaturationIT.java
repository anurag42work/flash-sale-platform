package com.flashsale.order;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.sql.Connection;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.test.annotation.DirtiesContext;

/**
 * Incident 008: when every database connection is busy, a request must be turned away quickly with 503 +
 * Retry-After, not queue for Hikari's default 30 s and then fail with a 500.
 *
 * <p>The test borrows every connection of the pool (2 here) and keeps them, then lists orders. The pool's
 * connection-timeout is NOT set here: the test checks the service's own default.
 */
@Import(TestcontainersConfiguration.class)
@DirtiesContext
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "spring.datasource.hikari.maximum-pool-size=2")
class PoolSaturationIT {

    private static final int POOL_SIZE = 2;
    /** Connection wait (2 s) + margin for a cold first request on a busy laptop / CI runner (measured 2.3-2.5 s). */
    private static final long MAX_MILLIS = 4000;
    /** The client gives up here, so a failing run does not wait for Hikari's 30 s. */
    private static final Duration CLIENT_TIMEOUT = Duration.ofSeconds(6);

    @LocalServerPort
    int port;

    @Autowired
    DataSource dataSource;

    @Test
    void busyPoolAnswers503WithRetryAfterQuickly() throws Exception {
        List<Connection> held = new ArrayList<>();
        try {
            for (int i = 0; i < POOL_SIZE; i++) {
                held.add(dataSource.getConnection()); // the whole pool is now in use
            }

            HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/orders"))
                    .header("X-User-Id", UUID.randomUUID().toString())
                    .timeout(CLIENT_TIMEOUT)
                    .GET()
                    .build();
            long started = System.nanoTime();
            HttpResponse<String> response;
            try (HttpClient client = HttpClient.newHttpClient()) {
                response = client.send(request, HttpResponse.BodyHandlers.ofString());
            } catch (HttpTimeoutException e) {
                fail("No answer within %s: the request is still queued for a database connection", CLIENT_TIMEOUT);
                return;
            }
            long millis = (System.nanoTime() - started) / 1_000_000;

            System.out.printf("%n=== INCIDENT 008: pool busy -> HTTP %d in %d ms, Retry-After %s, body %s ===%n%n",
                    response.statusCode(), millis, response.headers().firstValue("Retry-After").orElse("-"),
                    response.body());
            assertThat(response.statusCode()).isEqualTo(503);
            assertThat(millis).as("time to answer (ms)").isLessThan(MAX_MILLIS);
            assertThat(response.headers().firstValue("Retry-After")).hasValue("1");
            assertThat(response.headers().firstValue("Content-Type")).hasValue("application/problem+json");
            assertThat(response.body()).contains("\"status\":503");
        } finally {
            for (Connection connection : held) {
                connection.close(); // back to the pool
            }
        }
    }
}
