package com.flashsale.common.tracing;

import io.micrometer.tracing.exporter.SpanExportingPredicate;

/** Which finished spans are sent to Zipkin (step 4.2). Each service registers these as beans. */
public final class SpanFilters {

    private SpanFilters() {
    }

    /**
     * Drops the spans of {@code /actuator/**} requests: Docker health checks and Prometheus scrapes hit every service
     * every few seconds, and those spans would bury the real traffic in Zipkin (and fill its in-memory limit). Only the
     * span is dropped: the request still counts in the {@code http_server_requests} metrics.
     */
    public static SpanExportingPredicate withoutActuator() {
        return span -> {
            String uri = span.getTags().get("uri");
            return uri == null || !uri.startsWith("/actuator");
        };
    }
}
