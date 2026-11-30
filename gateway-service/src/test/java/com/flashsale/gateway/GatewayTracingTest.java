package com.flashsale.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.reactive.server.WebTestClient;

/**
 * Step 4.2: the gateway starts every trace and passes it on (W3C {@code traceparent}). It is the edge: a trace context
 * sent by a client is ignored, so a client can't pick trace ids or force its requests to be sampled, and the trace
 * baggage (correlationId, userId) comes only from the gateway.
 */
@AutoConfigureObservability // tracing is off in @SpringBootTest unless asked for; export to Zipkin stays off
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class GatewayTracingTest {

    private static final String CLIENT_TRACE_ID = "0af7651916cd43dd8448eb211c80319c";
    private static final RSAKey KEY = newKey();
    private static final FakeDownstream DOWNSTREAM = new FakeDownstream(KEY);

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

    @Test
    void theGatewaySetsCorrelationIdAndUserIdBaggageAndDropsTheClientsBaggage() {
        UUID user = UUID.randomUUID();
        client.get().uri("/api/orders/1")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + token(user))
                .header("X-Correlation-Id", "corr-123")
                .header("baggage", "userId=someone-else,correlationId=forged")
                .exchange().expectStatus().isOk();

        assertThat(DOWNSTREAM.lastRequest().get("baggage")).as("only the gateway's values, once")
                .containsExactly("correlationId=corr-123,userId=" + user);
    }

    @Test
    void anonymousRequestsCarryOnlyTheCorrelationIdAndNoClientTraceHeaders() {
        client.get().uri("/api/products")
                .header("baggage", "userId=someone-else")
                .header("b3", CLIENT_TRACE_ID + "-b7ad6b7169203331-1")
                .header("X-B3-TraceId", CLIENT_TRACE_ID)
                .header("userId", "someone-else") // Brave also reads each baggage field as a header of its own
                .header("correlationId", "forged")
                .exchange().expectStatus().isOk();

        String correlationId = DOWNSTREAM.lastRequest().getFirst("X-Correlation-Id");
        assertThat(DOWNSTREAM.lastRequest().get("baggage")).containsExactly("correlationId=" + correlationId);
        assertThat(DOWNSTREAM.lastRequest().containsKey("b3")).isFalse();
        assertThat(DOWNSTREAM.lastRequest().containsKey("X-B3-TraceId")).isFalse();
        assertThat(DOWNSTREAM.lastRequest().containsKey("userId")).isFalse();
        assertThat(DOWNSTREAM.lastRequest().containsKey("correlationId")).isFalse();
    }

    /** Signed like auth-service does it (RS256, kid, sub, roles, iss), with the key the fake JWKS serves. */
    private static String token(UUID userId) {
        JWTClaimsSet claims = new JWTClaimsSet.Builder()
                .issuer("flash-sale-auth")
                .subject(userId.toString())
                .claim("roles", List.of("USER"))
                .issueTime(new Date())
                .expirationTime(Date.from(Instant.now().plus(Duration.ofMinutes(15))))
                .build();
        try {
            SignedJWT jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(KEY.getKeyID()).build(),
                    claims);
            jwt.sign(new RSASSASigner(KEY));
            return jwt.serialize();
        } catch (JOSEException e) {
            throw new IllegalStateException(e);
        }
    }

    private static RSAKey newKey() {
        try {
            return new RSAKeyGenerator(2048).keyID("test-key").generate();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
