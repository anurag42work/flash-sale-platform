package com.flashsale.payment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.flashsale.common.event.EventEnvelope;
import com.flashsale.common.event.OrderCreated;
import com.flashsale.common.event.PaymentCompleted;
import com.flashsale.payment.payment.ResilientPaymentGateway;
import com.flashsale.payment.provider.MockPaymentProvider;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.tracing.BaggageInScope;
import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.header.Header;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.AfterEach;
import org.slf4j.MDC;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

/**
 * Step 4.2: payment-service continues the order's trace: Kafka listener → provider call (on the bulkhead's own
 * thread) → outbox → payment.completed. Without the explicit parent the provider span would start a new trace.
 */
@Import(TestcontainersConfiguration.class)
@DirtiesContext
@AutoConfigureObservability // tracing is off in @SpringBootTest unless asked for; export to Zipkin stays off
@SpringBootTest
@TestPropertySource(properties = {
        "payment.provider.latency-ms=0",
        "payment.provider.failure-rate-percent=0"
})
class PaymentTracingIT {

    private static final Duration DEADLINE = Duration.ofSeconds(30);

    @Autowired
    KafkaTemplate<String, String> kafka;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    ObjectMapper json;

    @Autowired
    Tracer tracer;

    @Autowired
    MeterRegistry meters;

    @MockitoSpyBean
    MockPaymentProvider provider;

    KafkaConsumer<String, String> consumer;

    @BeforeEach
    void setUp() {
        Properties props = new Properties();
        props.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, TestcontainersConfiguration.KAFKA.getBootstrapServers());
        props.put(ConsumerConfig.GROUP_ID_CONFIG, "test-" + UUID.randomUUID());
        props.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        consumer = new KafkaConsumer<>(props, new StringDeserializer(), new StringDeserializer());
        consumer.subscribe(List.of(PaymentCompleted.TOPIC));
    }

    @AfterEach
    void closeConsumer() {
        consumer.close();
    }

    @Test
    void theOrderCreatedTraceContinuesThroughTheProviderCallIntoPaymentCompleted() throws Exception {
        AtomicReference<String> providerTrace = new AtomicReference<>();
        AtomicReference<String> providerThread = new AtomicReference<>();
        AtomicReference<String> providerLogContext = new AtomicReference<>();
        doAnswer(call -> {
            Span current = tracer.currentSpan();
            providerTrace.set(current == null ? "none" : current.context().traceId());
            providerThread.set(Thread.currentThread().getName());
            // What a log line on this thread would carry (MDC): trace id + the gateway's baggage.
            providerLogContext.set(MDC.get("traceId") + " " + MDC.get("correlationId") + " " + MDC.get("userId"));
            return call.callRealMethod();
        }).when(provider).charge(any(), any());
        UUID orderId = UUID.randomUUID();
        OrderCreated data = new OrderCreated(orderId, UUID.randomUUID(), new BigDecimal("20.00"),
                List.of(new OrderCreated.Item(1, 2, new BigDecimal("10.00"))));
        EventEnvelope<OrderCreated> event = new EventEnvelope<>(UUID.randomUUID(), OrderCreated.TYPE,
                OrderCreated.VERSION, Instant.now(), data);

        Span order = tracer.nextSpan().name("test: order-service").start();
        try (Tracer.SpanInScope ignored = tracer.withSpan(order);
                BaggageInScope correlation = tracer.createBaggageInScope("correlationId", "corr-7");
                BaggageInScope user = tracer.createBaggageInScope("userId", data.userId().toString())) {
            // Spring Kafka's producer observation puts this span's context into the record headers.
            kafka.send(OrderCreated.TOPIC, orderId.toString(), json.writeValueAsString(event)).get(10, TimeUnit.SECONDS);
        } finally {
            order.end();
        }
        String traceId = order.context().traceId();

        ConsumerRecord<String, String> completed = awaitRecord(orderId);
        System.out.printf("%n=== TRACING: order trace %s, provider ran on %s in trace %s ===%n%n", traceId,
                providerThread.get(), providerTrace.get());
        assertThat(providerTrace.get()).as("the provider call (bulkhead thread) is in the order's trace")
                .isEqualTo(traceId);
        assertThat(jdbc.queryForObject("SELECT trace_headers->>'traceparent' FROM outbox WHERE aggregate_id = ?",
                String.class, orderId)).as("outbox row keeps the trace").contains(traceId);
        Header header = completed.headers().lastHeader("traceparent");
        assertThat(header).isNotNull();
        assertThat(new String(header.value(), StandardCharsets.UTF_8)).as("payment.completed is in the same trace")
                .contains(traceId);
        assertThat(providerLogContext.get()).as("MDC on the bulkhead thread")
                .isEqualTo(traceId + " corr-7 " + data.userId());
        assertThat(meters.find(ResilientPaymentGateway.CHARGE_OBSERVATION).timer()).as("provider timer")
                .isNotNull();
    }

    private ConsumerRecord<String, String> awaitRecord(UUID key) {
        long end = System.nanoTime() + DEADLINE.toNanos();
        while (System.nanoTime() < end) {
            for (ConsumerRecord<String, String> record : consumer.poll(Duration.ofMillis(500))) {
                if (key.toString().equals(record.key())) {
                    return record;
                }
            }
        }
        throw new AssertionError("no payment.completed for " + key + " within " + DEADLINE);
    }
}
