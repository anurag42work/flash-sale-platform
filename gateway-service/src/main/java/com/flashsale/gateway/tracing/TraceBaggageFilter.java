package com.flashsale.gateway.tracing;

import com.flashsale.common.web.Headers;
import java.util.List;
import java.util.Optional;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.core.Ordered;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

/**
 * The gateway is the only place that sets the trace baggage {@code correlationId} and {@code userId} (step 4.2,
 * decision 015). The services read it from the W3C {@code baggage} header, pass it on (HTTP, Kafka, outbox) and put
 * it into every log line (MDC).
 *
 * <p>On every routed request:
 * <ol>
 *   <li>remove every trace header the client sent ({@code traceparent}, {@code baggage}, B3 ...). The gateway forwards
 *       client headers as they are, so without this a client could write {@code baggage: userId=<someone else>} into
 *       our logs. The routing filter adds the gateway's own {@code traceparent} afterwards.</li>
 *   <li>set {@code baggage} from trusted values only: the correlation id that {@code CorrelationIdFilter} validated
 *       and the subject of the validated JWT (none for anonymous requests).</li>
 * </ol>
 * The header is written directly: setting baggage through the Tracer API here would land on Spring Security's
 * observation, not on the span the routing filter propagates (tried in 4.2b, the values never left the gateway).
 */
@Component
class TraceBaggageFilter implements GlobalFilter, Ordered {

    static final String CORRELATION_ID = "correlationId";
    static final String USER_ID = "userId";

    /**
     * Every trace header a client could send: W3C trace context + baggage, B3 single and multi, and the baggage fields
     * by name (Brave also propagates each remote baggage field as a header of its own, and the services read those).
     */
    static final List<String> CLIENT_TRACE_HEADERS = List.of("traceparent", "tracestate", "baggage", "b3",
            "X-B3-TraceId", "X-B3-SpanId", "X-B3-ParentSpanId", "X-B3-Sampled", "X-B3-Flags", CORRELATION_ID, USER_ID);

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        // Validated by CorrelationIdFilter ([A-Za-z0-9-], max 64), so it needs no escaping in the baggage header.
        String correlationId = exchange.getRequest().getHeaders().getFirst(Headers.CORRELATION_ID);
        return exchange.getPrincipal()
                .filter(JwtAuthenticationToken.class::isInstance)
                .map(principal -> Optional.of(((JwtAuthenticationToken) principal).getToken().getSubject()))
                .defaultIfEmpty(Optional.empty())
                .flatMap(userId -> chain.filter(exchange.mutate()
                        .request(request -> request.headers(headers -> {
                            CLIENT_TRACE_HEADERS.forEach(headers::remove);
                            String baggage = baggage(correlationId, userId);
                            if (!baggage.isEmpty()) {
                                headers.set("baggage", baggage);
                            }
                        }))
                        .build()));
    }

    /** W3C baggage: comma-separated key=value. The subject is the user's UUID, which needs no escaping either. */
    static String baggage(String correlationId, Optional<String> userId) {
        StringBuilder value = new StringBuilder();
        if (correlationId != null) {
            value.append(CORRELATION_ID).append('=').append(correlationId);
        }
        userId.ifPresent(id -> value.append(value.isEmpty() ? "" : ",").append(USER_ID).append('=').append(id));
        return value.toString();
    }

    // Same place as IdentityHeadersFilter: before the routing filters send the request downstream.
    @Override
    public int getOrder() {
        return Ordered.HIGHEST_PRECEDENCE;
    }
}
