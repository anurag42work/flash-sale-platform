package com.flashsale.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import java.time.Duration;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.HttpStatus;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.reactive.server.WebTestClient;

/**
 * Day 2 review, finding 2: without a response timeout, a hung service holds the client's request (and a gateway
 * connection) for as long as it hangs. With one, the gateway gives up and answers 504.
 * The test shortens the 15 s production value to 1 s; the production value is pinned separately.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "spring.cloud.gateway.server.webflux.httpclient.response-timeout=1s")
class GatewayTimeoutTest {

    private static final FakeDownstream DOWNSTREAM = new FakeDownstream(newKey());

    @DynamicPropertySource
    static void routeToFakeDownstream(DynamicPropertyRegistry registry) {
        registry.add("CATALOG_URL", DOWNSTREAM::baseUrl);
    }

    @Autowired
    WebTestClient client;

    @BeforeEach
    void reset() {
        DOWNSTREAM.reset();
    }

    @Test
    void hungDownstreamGets504AfterTheResponseTimeout() {
        DOWNSTREAM.delay(5000);

        long start = System.nanoTime();
        HttpStatus status = HttpStatus.valueOf(client.mutate().responseTimeout(Duration.ofSeconds(10)).build()
                .get().uri("/api/products").exchange().returnResult(String.class).getStatus().value());
        long millis = (System.nanoTime() - start) / 1_000_000;
        System.out.printf("%n=== REVIEW (gateway timeout): downstream hangs 5 s -> HTTP %d after %d ms ===%n%n",
                status.value(), millis);

        assertThat(status).isEqualTo(HttpStatus.GATEWAY_TIMEOUT);
        assertThat(millis).as("gave up after ~1 s, not after 5 s").isBetween(900L, 3000L);
    }

    @Test
    void normalDownstreamIsNotAffected() {
        client.get().uri("/api/products").exchange().expectStatus().isOk();
    }

    /** The values in application.yml itself (this test's context overrides the response timeout). */
    @Test
    void productionTimeoutsArePinned() throws Exception {
        PropertySource<?> yml = new YamlPropertySourceLoader()
                .load("application", new ClassPathResource("application.yml")).get(0);

        assertThat(String.valueOf(yml.getProperty("spring.cloud.gateway.server.webflux.httpclient.connect-timeout")))
                .isEqualTo("2000");
        assertThat(String.valueOf(yml.getProperty("spring.cloud.gateway.server.webflux.httpclient.response-timeout")))
                .isEqualTo("15s");
    }

    private static RSAKey newKey() {
        try {
            return new RSAKeyGenerator(2048).keyID("timeout-test-key").generate();
        } catch (JOSEException e) {
            throw new IllegalStateException(e);
        }
    }
}
