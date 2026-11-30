package com.flashsale.common.tracing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import brave.Tracing;
import brave.propagation.ThreadLocalCurrentTraceContext;
import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import io.micrometer.tracing.brave.bridge.BraveBaggageManager;
import io.micrometer.tracing.brave.bridge.BraveCurrentTraceContext;
import io.micrometer.tracing.brave.bridge.BravePropagator;
import io.micrometer.tracing.brave.bridge.BraveTracer;
import io.micrometer.tracing.exporter.FinishedSpan;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class OutboxTracingTest {

    private final List<brave.handler.MutableSpan> finished = new ArrayList<>();
    private final Tracing tracing = Tracing.newBuilder()
            .currentTraceContext(ThreadLocalCurrentTraceContext.create())
            .addSpanHandler(new brave.handler.SpanHandler() {
                @Override
                public boolean end(brave.propagation.TraceContext context, brave.handler.MutableSpan span,
                        Cause cause) {
                    finished.add(span);
                    return true;
                }
            })
            .build();
    private final Tracer tracer = new BraveTracer(tracing.tracer(),
            new BraveCurrentTraceContext(tracing.currentTraceContext()), new BraveBaggageManager());
    private final OutboxTracing outbox = new OutboxTracing(tracer, new BravePropagator(tracing));

    @AfterEach
    void close() {
        tracing.close();
    }

    @Test
    void theRelaySpanContinuesTheTraceThatWroteTheRow() {
        Span request = tracer.nextSpan().name("http post /api/orders").start();
        Map<String, String> stored;
        try (Tracer.SpanInScope ignored = tracer.withSpan(request)) {
            stored = outbox.currentHeaders();
        } finally {
            request.end();
        }
        assertThat(stored).isNotEmpty();
        assertThat(tracer.currentSpan()).isNull(); // like the scheduler thread: no trace

        try (OutboxTracing.Scope ignored = outbox.continueTrace("outbox publish", stored)) {
            Span current = tracer.currentSpan();
            assertThat(current.context().traceId()).isEqualTo(request.context().traceId());
            assertThat(current.context().parentId()).isEqualTo(request.context().spanId());
        }
        assertThat(tracer.currentSpan()).isNull();
        assertThat(finished).extracting(brave.handler.MutableSpan::name)
                .containsExactly("http post /api/orders", "outbox publish");
    }

    @Test
    void withoutStoredHeadersTheRelayStartsANewTrace() {
        assertThat(outbox.currentHeaders()).isEmpty();
        try (OutboxTracing.Scope ignored = outbox.continueTrace("outbox publish", Map.of())) {
            assertThat(tracer.currentSpan()).isNotNull();
            assertThat(tracer.currentSpan().context().parentId()).isNull();
        }
        assertThat(finished).hasSize(1);
    }

    @Test
    void actuatorSpansAreNotExported() {
        assertThat(SpanFilters.withoutActuator().isExportable(span("/actuator/prometheus"))).isFalse();
        assertThat(SpanFilters.withoutActuator().isExportable(span("/actuator/health/readiness"))).isFalse();
        assertThat(SpanFilters.withoutActuator().isExportable(span("/api/orders"))).isTrue();
        assertThat(SpanFilters.withoutActuator().isExportable(span(null))).isTrue(); // e.g. a Kafka span
    }

    private static FinishedSpan span(String uri) {
        FinishedSpan span = mock(FinishedSpan.class);
        when(span.getTags()).thenReturn(uri == null ? Map.of() : Map.of("uri", uri));
        return span;
    }
}
