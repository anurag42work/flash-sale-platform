package com.flashsale.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.cloud.gateway.config.GatewayProperties;
import org.springframework.cloud.gateway.filter.FilterDefinition;

/**
 * Step 4.3: the rate limits come from env for a load-test window (RATE_LIMIT_..., runbook section 15) and fall back to
 * the production values. GatewayRateLimitIT proves the production values in action (429 after the 5th login).
 */
class RateLimitConfigTest {

    @Nested
    @SpringBootTest
    class WithoutEnv {

        @Autowired
        GatewayProperties gateway;

        @Test
        void theProductionLimitsApply() {
            assertThat(limiter(gateway, "auth-login")).containsEntry("redis-rate-limiter.replenishRate", "1")
                    .containsEntry("redis-rate-limiter.burstCapacity", "60")
                    .containsEntry("redis-rate-limiter.requestedTokens", "12");
            assertThat(limiter(gateway, "catalog")).containsEntry("redis-rate-limiter.replenishRate", "20");
            assertThat(limiter(gateway, "order-create")).containsEntry("redis-rate-limiter.burstCapacity", "5");
        }
    }

    @Nested
    @SpringBootTest(properties = {
            "RATE_LIMIT_LOGIN_REPLENISH=50", "RATE_LIMIT_LOGIN_BURST=200", "RATE_LIMIT_LOGIN_TOKENS=1",
            "RATE_LIMIT_AUTH_REPLENISH=50", "RATE_LIMIT_AUTH_BURST=200"})
    class WithLoadTestEnv {

        @Autowired
        GatewayProperties gateway;

        @Test
        void theEnvValuesReplaceThem() {
            assertThat(limiter(gateway, "auth-login")).containsEntry("redis-rate-limiter.replenishRate", "50")
                    .containsEntry("redis-rate-limiter.burstCapacity", "200")
                    .containsEntry("redis-rate-limiter.requestedTokens", "1");
            assertThat(limiter(gateway, "auth")).containsEntry("redis-rate-limiter.replenishRate", "50")
                    .containsEntry("redis-rate-limiter.burstCapacity", "200");
            assertThat(limiter(gateway, "catalog")).as("not raised: per user with a token")
                    .containsEntry("redis-rate-limiter.replenishRate", "20");
        }
    }

    private static Map<String, String> limiter(GatewayProperties gateway, String routeId) {
        return gateway.getRoutes().stream()
                .filter(route -> route.getId().equals(routeId))
                .flatMap(route -> route.getFilters().stream())
                .filter(filter -> filter.getName().equals("RequestRateLimiter"))
                .map(FilterDefinition::getArgs)
                .findFirst()
                .orElseThrow(() -> new AssertionError("no RequestRateLimiter on route " + routeId));
    }
}
