package com.flashsale.order;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.flashsale.common.event.EventEnvelope;
import com.flashsale.common.event.OrderCreated;
import com.flashsale.common.event.OrderFailed;
import com.flashsale.common.event.PaymentFailed;
import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.header.Header;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.context.annotation.Import;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Step 4.2: one order is one trace, across the outbox and Kafka. Without the stored trace headers the relay (a
 * scheduler thread) would publish every event in a new trace.
 *
 * <p>Each test opens a span itself (as the gateway or payment-service would) and checks that its trace id arrives
 * at catalog, in the outbox row and in the Kafka record headers (W3C {@code traceparent}).
 */
@Import(TestcontainersConfiguration.class)
@DirtiesContext
@AutoConfigureObservability // tracing is off in @SpringBootTest unless asked for; export to Zipkin stays off
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        // JSON logs as in compose (4.2b): one test reads the order's log line and checks its trace fields.
        properties = "logging.structured.format.console=ecs")
@ExtendWith(OutputCaptureExtension.class)
class OrderTracingIT {

    private static final ParameterizedTypeReference<Map<String, Object>> JSON = new ParameterizedTypeReference<>() {
    };
    private static final FakeCatalog CATALOG = new FakeCatalog();
    private static final Duration DEADLINE = Duration.ofSeconds(30);

    @DynamicPropertySource
    static void catalog(DynamicPropertyRegistry registry) {
        registry.add("catalog.base-url", CATALOG::baseUrl);
    }

    @Autowired
    TestRestTemplate rest;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    ObjectMapper json;

    @Autowired
    KafkaTemplate<String, String> kafka;

    @Autowired
    Tracer tracer;

    KafkaConsumer<String, String> consumer;

    @BeforeEach
    void setUp() {
        CATALOG.reset();
        CATALOG.product(1, "10.00", 100);
        Properties props = new Properties();
        props.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, TestcontainersConfiguration.KAFKA.getBootstrapServers());
        props.put(ConsumerConfig.GROUP_ID_CONFIG, "test-" + UUID.randomUUID());
        props.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        consumer = new KafkaConsumer<>(props, new StringDeserializer(), new StringDeserializer());
        consumer.subscribe(List.of(OrderCreated.TOPIC, OrderFailed.TOPIC));
    }

    @AfterEach
    void closeConsumer() {
        consumer.close();
    }

    @Test
    void theOrderRequestTheCatalogCallAndTheOrderCreatedEventAreOneTrace() throws Exception {
        Span caller = tracer.nextSpan().name("test: gateway").start();
        UUID orderId;
        try (Tracer.SpanInScope ignored = tracer.withSpan(caller)) {
            orderId = createOrder(caller);
        } finally {
            caller.end();
        }
        String traceId = caller.context().traceId();

        assertThat(CATALOG.lastTraceparent()).as("order -> catalog carries the trace").contains(traceId);
        String stored = jdbc.queryForObject("SELECT trace_headers->>'traceparent' FROM outbox WHERE aggregate_id = ?"
                + " AND topic = ?", String.class, orderId, OrderCreated.TOPIC);
        assertThat(stored).as("outbox row keeps the request's trace").contains(traceId);
        ConsumerRecord<String, String> event = awaitRecord(OrderCreated.TOPIC, orderId);
        String published = traceparent(event);
        System.out.printf("%n=== TRACING: request trace %s -> outbox %s -> Kafka %s ===%n%n", traceId, stored,
                published);
        assertThat(published).as("the relay publishes in the same trace").contains(traceId);
        assertThat(published).as("but as a new span (outbox publish)").isNotEqualTo(stored);
    }

    @Test
    void aConsumedPaymentFailedContinuesIntoTheOrderFailedEvent() throws Exception {
        UUID orderId = createOrder(null);
        EventEnvelope<PaymentFailed> event = new EventEnvelope<>(UUID.randomUUID(), PaymentFailed.TYPE, 1,
                Instant.now(), new PaymentFailed(orderId, UUID.randomUUID(), "DECLINED"));

        Span payment = tracer.nextSpan().name("test: payment-service").start();
        try (Tracer.SpanInScope ignored = tracer.withSpan(payment)) {
            // Spring Kafka's producer observation puts this span's context into the record headers.
            kafka.send(PaymentFailed.TOPIC, orderId.toString(), json.writeValueAsString(event))
                    .get(10, TimeUnit.SECONDS);
        } finally {
            payment.end();
        }

        ConsumerRecord<String, String> failed = awaitRecord(OrderFailed.TOPIC, orderId);
        assertThat(traceparent(failed)).as("listener -> saga -> outbox -> order.failed is one trace")
                .contains(payment.context().traceId());
    }

    @Test
    void theGatewaysBaggageIsInTheJsonLogLineAndTravelsWithTheEvent(CapturedOutput output) throws Exception {
        UUID user = UUID.randomUUID();
        String traceId = "0af7651916cd43dd8448eb211c80319c";
        HttpHeaders headers = new HttpHeaders();
        headers.set("X-User-Id", user.toString());
        headers.set("Idempotency-Key", UUID.randomUUID().toString());
        // What the gateway sends (TraceBaggageFilter + its routing span).
        headers.set("traceparent", "00-" + traceId + "-b7ad6b7169203331-01");
        headers.set("baggage", "correlationId=corr-42,userId=" + user);
        Map<String, Object> body = Map.of("items", List.of(Map.of("productId", 1, "quantity", 1)));
        ResponseEntity<Map<String, Object>> response = rest.exchange("/api/orders", HttpMethod.POST,
                new HttpEntity<>(body, headers), JSON);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        String orderId = (String) response.getBody().get("id");

        String line = output.getOut().lines().filter(l -> l.contains("Order " + orderId + " accepted"))
                .findFirst().orElseThrow();
        System.out.printf("%n=== LOG LINE: %s ===%n%n", line);
        JsonNode log = json.readTree(line);
        assertThat(log.get("traceId").asText()).isEqualTo(traceId);
        assertThat(log.get("spanId").asText()).hasSize(16);
        assertThat(log.get("correlationId").asText()).isEqualTo("corr-42");
        assertThat(log.get("userId").asText()).isEqualTo(user.toString());

        Header baggage = awaitRecord(OrderCreated.TOPIC, UUID.fromString(orderId)).headers().lastHeader("baggage");
        assertThat(baggage).as("baggage header on order.created").isNotNull();
        assertThat(new String(baggage.value(), StandardCharsets.UTF_8))
                .contains("correlationId=corr-42", "userId=" + user);
    }

    /** The test span's context goes out as traceparent (TestRestTemplate itself is not traced). */
    private UUID createOrder(Span caller) {
        HttpHeaders headers = new HttpHeaders();
        headers.set("X-User-Id", UUID.randomUUID().toString());
        headers.set("Idempotency-Key", UUID.randomUUID().toString());
        if (caller != null) {
            headers.set("traceparent", "00-" + caller.context().traceId() + "-" + caller.context().spanId() + "-01");
        }
        Map<String, Object> body = Map.of("items", List.of(Map.of("productId", 1, "quantity", 1)));
        ResponseEntity<Map<String, Object>> response = rest.exchange("/api/orders", HttpMethod.POST,
                new HttpEntity<>(body, headers), JSON);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        return UUID.fromString((String) response.getBody().get("id"));
    }

    private static String traceparent(ConsumerRecord<String, String> record) {
        Header header = record.headers().lastHeader("traceparent");
        assertThat(header).as("traceparent header on " + record.topic()).isNotNull();
        return new String(header.value(), StandardCharsets.UTF_8);
    }

    private ConsumerRecord<String, String> awaitRecord(String topic, UUID key) {
        long end = System.nanoTime() + DEADLINE.toNanos();
        while (System.nanoTime() < end) {
            for (ConsumerRecord<String, String> record : consumer.poll(Duration.ofMillis(500))) {
                if (record.topic().equals(topic) && key.toString().equals(record.key())) {
                    return record;
                }
            }
        }
        throw new AssertionError("no " + topic + " record for " + key + " within " + DEADLINE);
    }
}
