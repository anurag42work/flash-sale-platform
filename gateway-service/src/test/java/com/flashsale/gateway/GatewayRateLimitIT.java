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
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.reactive.server.EntityExchangeResult;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * Step 2.7: Redis token-bucket rate limiting in the gateway, with a real Redis (Testcontainers) and a fake
 * downstream. Limits are the ones in application.yml. Buckets are emptied (FLUSHALL) before every test.
 */
@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class GatewayRateLimitIT {

    @Container
    @ServiceConnection(name = "redis")
    static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7.4.12-alpine").withExposedPorts(6379);

    private static final String ISSUER = "flash-sale-auth";
    private static final RSAKey SIGNING_KEY = newKey();
    private static final FakeDownstream DOWNSTREAM = new FakeDownstream(SIGNING_KEY);

    @DynamicPropertySource
    static void routeToFakeDownstream(DynamicPropertyRegistry registry) {
        registry.add("AUTH_URL", DOWNSTREAM::baseUrl);
        registry.add("CATALOG_URL", DOWNSTREAM::baseUrl);
        registry.add("ORDER_URL", DOWNSTREAM::baseUrl);
        registry.add("AUTH_JWKS_URI", () -> DOWNSTREAM.baseUrl() + "/.well-known/jwks.json");
        registry.add("JWT_ISSUER", () -> ISSUER);
    }

    @Autowired
    WebTestClient client;

    @BeforeEach
    void emptyBuckets() throws Exception {
        REDIS.execInContainer("redis-cli", "FLUSHALL");
        DOWNSTREAM.reset();
    }

    @Test
    void sixthLoginFromOneAddressGets429ProblemWithRetryAfterAndNeverReachesAuth() {
        List<Integer> statuses = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            statuses.add(login().getStatus().value());
        }
        EntityExchangeResult<String> sixth = login();
        System.out.printf("%n=== RATE LIMIT (login): attempts 1-5 -> %s, 6th -> %d, Retry-After %s, reached auth %d ===%n%n",
                statuses, sixth.getStatus().value(), sixth.getResponseHeaders().getFirst(HttpHeaders.RETRY_AFTER),
                DOWNSTREAM.requests());

        assertThat(statuses).containsOnly(200);
        assertThat(sixth.getStatus()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        assertThat(sixth.getResponseHeaders().getContentType()).isEqualTo(MediaType.APPLICATION_PROBLEM_JSON);
        assertThat(sixth.getResponseHeaders().getFirst(HttpHeaders.RETRY_AFTER))
                .as("12 tokens per login / 1 token per second").isEqualTo("12");
        assertThat(sixth.getResponseBody()).contains("\"status\":429").contains("\"instance\":\"/api/auth/login\"");
        assertThat(DOWNSTREAM.requests()).as("the 6th never reached auth-service").isEqualTo(5);
    }

    /**
     * Step 3.1: behind Nginx every request arrives from the same TCP peer (the Docker bridge address). Nginx puts the
     * real client in X-Forwarded-For (overwriting whatever the client sent), so the gateway must key on that header,
     * or one user's failed logins would lock out everybody.
     */
    @Test
    void loginLimitIsPerForwardedClientAddressBehindTheProxy() {
        List<Integer> first = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            first.add(loginFrom("203.0.113.1").getStatus().value());
        }
        int second = loginFrom("203.0.113.2").getStatus().value();
        System.out.printf("%n=== RATE LIMIT (login via proxy): client .1 x6 -> %s, client .2 -> %d ===%n%n", first, second);

        assertThat(first.subList(0, 5)).containsOnly(200);
        assertThat(first.get(5)).as("client .1 used up its own bucket").isEqualTo(429);
        assertThat(second).as("client .2 has its own bucket, although the TCP peer is the same").isEqualTo(200);
    }

    @Test
    void loginLimitDoesNotUseUpTheOtherAuthEndpoints() {
        for (int i = 0; i < 6; i++) {
            login();
        }

        client.post().uri("/api/auth/register").contentType(MediaType.APPLICATION_JSON).bodyValue("{}")
                .exchange().expectStatus().isOk();
    }

    @Test
    void orderLimitIsPerUser() {
        String alice = token(UUID.randomUUID());
        String bob = token(UUID.randomUUID());
        List<EntityExchangeResult<String>> aliceResults = ordersUntilRejected(alice);
        int bobStatus = order(bob).getStatus().value();
        List<Integer> aliceStatuses = aliceResults.stream().map(r -> r.getStatus().value()).toList();
        System.out.printf("%n=== RATE LIMIT (orders): alice POSTs until the first 429 -> %s, bob -> %d ===%n%n",
                aliceStatuses, bobStatus);

        assertThat(aliceStatuses.subList(0, 5)).as("burst capacity 5").containsOnly(200);
        EntityExchangeResult<String> rejected = aliceResults.get(aliceResults.size() - 1);
        assertThat(rejected.getStatus()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        // Read Retry-After from the rejected response itself. A later extra request may already be allowed:
        // the bucket refills 2 tokens per second (that's how the first version of this test was flaky).
        assertThat(rejected.getResponseHeaders().getFirst(HttpHeaders.RETRY_AFTER))
                .as("1 token per order / 2 tokens per second, rounded up").isEqualTo("1");
        assertThat(bobStatus).as("bob has his own bucket").isEqualTo(200);
    }

    @Test
    void bucketRefillsOverTime() throws Exception {
        String alice = token(UUID.randomUUID());
        List<EntityExchangeResult<String>> burst = ordersUntilRejected(alice);
        assertThat(burst.get(burst.size() - 1).getStatus()).as("the bucket ran empty")
                .isEqualTo(HttpStatus.TOO_MANY_REQUESTS);

        Thread.sleep(1100); // 2 tokens per second

        assertThat(order(alice).getStatus()).isEqualTo(HttpStatus.OK);
    }

    /**
     * POSTs orders until the first 429 (at most 20). Not a fixed count: the bucket refills 2 tokens per second, so on a
     * slow machine (CI runner, ~50-80 ms per request) a 6th request can already find a fresh token. The first 5 always
     * pass (burst capacity), and some later one must be rejected because requests come faster than 2 per second.
     */
    private List<EntityExchangeResult<String>> ordersUntilRejected(String token) {
        List<EntityExchangeResult<String>> results = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            EntityExchangeResult<String> result = order(token);
            results.add(result);
            if (result.getStatus().value() == 429) {
                break;
            }
        }
        return results;
    }

    @Test
    void normalBrowsingIsNotLimited() {
        for (int i = 0; i < 30; i++) {
            client.get().uri("/api/products?page=0").exchange().expectStatus().isOk();
        }
    }

    private EntityExchangeResult<String> login() {
        return client.post().uri("/api/auth/login").contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"email\":\"a@example.com\",\"password\":\"wrong-password\"}")
                .exchange().expectBody(String.class).returnResult();
    }

    private EntityExchangeResult<String> loginFrom(String forwardedFor) {
        return client.post().uri("/api/auth/login").contentType(MediaType.APPLICATION_JSON)
                .header("X-Forwarded-For", forwardedFor)
                .bodyValue("{\"email\":\"a@example.com\",\"password\":\"wrong-password\"}")
                .exchange().expectBody(String.class).returnResult();
    }

    private EntityExchangeResult<String> order(String token) {
        return client.post().uri("/api/orders").contentType(MediaType.APPLICATION_JSON)
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .bodyValue("{\"items\":[{\"productId\":1,\"quantity\":1}]}")
                .exchange().expectBody(String.class).returnResult();
    }

    private static String token(UUID userId) {
        Instant now = Instant.now();
        JWTClaimsSet claims = new JWTClaimsSet.Builder()
                .issuer(ISSUER)
                .subject(userId.toString())
                .claim("roles", List.of("USER"))
                .issueTime(Date.from(now))
                .expirationTime(Date.from(now.plus(Duration.ofMinutes(15))))
                .build();
        try {
            SignedJWT jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(SIGNING_KEY.getKeyID()).build(),
                    claims);
            jwt.sign(new RSASSASigner(SIGNING_KEY));
            return jwt.serialize();
        } catch (JOSEException e) {
            throw new IllegalStateException(e);
        }
    }

    private static RSAKey newKey() {
        try {
            return new RSAKeyGenerator(2048).keyID("rate-limit-test-key").generate();
        } catch (JOSEException e) {
            throw new IllegalStateException(e);
        }
    }
}
