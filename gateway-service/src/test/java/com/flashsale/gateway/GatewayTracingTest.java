package com.flashsale.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.reactive.server.WebTestClient;

/**
 * Step 4.2: the gateway starts every trace and passes it on (W3C {@code traceparent}). It is the edge: a trace context
 * sent by a client is ignored, so a client can't pick trace ids or force its requests to be sampled.
 */
@AutoConfigureObservability // tracing is off in @SpringBootTest unless asked for; export to Zipkin stays off
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class GatewayTracingTest {

    private static final String CLIENT_TRACE_ID = "0af7651916cd43dd8448eb211c80319c";
    private static final FakeDownstream DOWNSTREAM = new FakeDownstream(newKey());

    @DynamicPropertySource
    static void routeToFakeDownstream(DynamicPropertyRegistry registry) {
        registry.add("AUTH_URL", DOWNSTREAM::baseUrl);
        registry.add("CATALOG_URL", DOWNSTREAM::baseUrl);
        registry.add("ORDER_URL", DOWNSTREAM::baseUrl);
        registry.add("AUTH_JWKS_URI", () -> DOWNSTREAM.baseUrl() + "/.well-known/jwks.json");
    }

    @Autowired
    WebTestClient client;

    @BeforeEach
    void resetDownstream() {
        DOWNSTREAM.reset();
    }

    @Test
    void theRoutedRequestCarriesTheGatewaysTrace() {
        client.get().uri("/api/products").exchange().expectStatus().isOk();

        String traceparent = DOWNSTREAM.lastRequest().getFirst("traceparent");
        assertThat(traceparent).as("W3C trace context for the downstream service")
                .matches("00-[0-9a-f]{32}-[0-9a-f]{16}-01");
    }

    @Test
    void aTraceContextSentByTheClientIsIgnored() {
        client.get().uri("/api/products")
                .header("traceparent", "00-" + CLIENT_TRACE_ID + "-b7ad6b7169203331-01")
                .exchange().expectStatus().isOk();

        String traceparent = DOWNSTREAM.lastRequest().getFirst("traceparent");
        System.out.printf("%n=== TRACING: client sent trace %s, downstream got %s ===%n%n", CLIENT_TRACE_ID,
                traceparent);
        assertThat(traceparent).isNotNull().doesNotContain(CLIENT_TRACE_ID);
    }

    private static RSAKey newKey() {
        try {
            return new RSAKeyGenerator(2048).keyID("test-key").generate();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
