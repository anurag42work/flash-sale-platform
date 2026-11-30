package com.flashsale.payment.tracing;

import com.flashsale.common.tracing.OutboxTracing;
import com.flashsale.common.tracing.SpanFilters;
import io.micrometer.tracing.Tracer;
import io.micrometer.tracing.exporter.SpanExportingPredicate;
import io.micrometer.tracing.propagation.Propagator;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Tracing (step 4.2, docs/decisions/015-tracing-logs.md): the outbox keeps the trace, actuator spans are dropped. */
@Configuration(proxyBeanMethods = false)
class TracingConfig {

    // With tracing off (tests without @AutoConfigureObservability) Spring Boot provides a no-op Tracer but no
    // Propagator; the no-op one then stores no headers.
    @Bean
    OutboxTracing outboxTracing(Tracer tracer, ObjectProvider<Propagator> propagator) {
        return new OutboxTracing(tracer, propagator.getIfAvailable(() -> Propagator.NOOP));
    }

    @Bean
    SpanExportingPredicate withoutActuatorSpans() {
        return SpanFilters.withoutActuator();
    }
}
