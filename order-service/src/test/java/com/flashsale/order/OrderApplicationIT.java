package com.flashsale.order;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.context.annotation.Import;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;

@Import(TestcontainersConfiguration.class)
// Close this context after the class: a cached context keeps its Kafka listeners and outbox relay running and
// would react to the next test class's events on the shared broker.
@DirtiesContext
// Tests turn metrics export off by default; this test scrapes /actuator/prometheus (step 4.1).
@AutoConfigureObservability(tracing = false)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class OrderApplicationIT {

    @Autowired
    TestRestTemplate rest;

    @Autowired
    JdbcTemplate jdbc;

    @Test
    void healthIsUp() {
        var response = rest.getForEntity("/actuator/health", String.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).contains("\"status\":\"UP\"");
    }

    /** What Prometheus scrapes (step 4.1): our own metrics plus the ones the dashboards use. */
    @Test
    void prometheusEndpointHasTheCustomAndStandardMetrics() {
        rest.getForEntity("/actuator/health", String.class); // at least one request for http_server_requests

        var response = rest.getForEntity("/actuator/prometheus", String.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).contains(
                "orders_placed_total",
                "idempotency_replays_total",
                "outbox_pending",
                "http_server_requests_seconds_bucket", // histogram: p95/p99 in Grafana
                "hikaricp_connections_active",
                "jvm_memory_used_bytes",
                "kafka_consumer_fetch_manager_records_lag_max"); // consumer lag, from the Kafka client itself
    }

    @Test
    void flywayCreatedTheSchema() {
        List<String> tables = jdbc.queryForList(
                "SELECT table_name FROM information_schema.tables "
                        + "WHERE table_schema = 'public' AND table_name <> 'flyway_schema_history'",
                String.class);

        assertThat(tables).containsExactlyInAnyOrder("orders", "order_items", "idempotency_keys", "outbox", "job_locks",
                "processed_events");
    }
}
