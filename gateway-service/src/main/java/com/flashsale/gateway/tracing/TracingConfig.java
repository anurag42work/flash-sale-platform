package com.flashsale.gateway.tracing;

import com.flashsale.common.tracing.SpanFilters;
import io.micrometer.tracing.exporter.SpanExportingPredicate;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Tracing (step 4.2, docs/decisions/015-tracing-logs.md): actuator spans are dropped. */
@Configuration(proxyBeanMethods = false)
class TracingConfig {

    @Bean
    SpanExportingPredicate withoutActuatorSpans() {
        return SpanFilters.withoutActuator();
    }
}
