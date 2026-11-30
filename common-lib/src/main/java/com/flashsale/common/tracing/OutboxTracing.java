package com.flashsale.common.tracing;

import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import io.micrometer.tracing.propagation.Propagator;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Carries a trace across the transactional outbox (step 4.2).
 *
 * <p>Without it one order is two traces: the HTTP request writes the outbox row, and the relay publishes it later from
 * a scheduler thread that has no trace context, so Kafka gets a new trace. With it:
 * <ol>
 *   <li>{@link #currentHeaders()} when the row is written: the current trace as propagation headers (W3C
 *       {@code traceparent} + baggage), stored with the row.</li>
 *   <li>{@link #continueTrace(String, Map)} when the relay publishes it: a span that continues that trace. Spring
 *       Kafka's observation then puts it into the record headers, and the consumer continues the same trace.</li>
 * </ol>
 */
public final class OutboxTracing {

    private final Tracer tracer;
    private final Propagator propagator;

    public OutboxTracing(Tracer tracer, Propagator propagator) {
        this.tracer = tracer;
        this.propagator = propagator;
    }

    /** The current trace as propagation headers; empty when there is no current span (e.g. tracing off). */
    public Map<String, String> currentHeaders() {
        Span span = tracer.currentSpan();
        if (span == null) {
            return Map.of();
        }
        Map<String, String> headers = new LinkedHashMap<>();
        propagator.inject(span.context(), headers, Map::put);
        return headers;
    }

    /**
     * Starts a span named {@code name} that continues the trace in {@code headers} (a new trace when they are empty,
     * e.g. rows written before step 4.2) and makes it current. Close the scope to end the span.
     */
    public Scope continueTrace(String name, Map<String, String> headers) {
        Span span = headers.isEmpty()
                ? tracer.nextSpan().name(name).start()
                : propagator.extract(headers, Map::get).name(name).start();
        Tracer.SpanInScope inScope = tracer.withSpan(span);
        return () -> {
            inScope.close();
            span.end();
        };
    }

    /** An open span; {@link #close()} ends it. No checked exception, so it fits a plain try-with-resources. */
    public interface Scope extends AutoCloseable {
        @Override
        void close();
    }
}
