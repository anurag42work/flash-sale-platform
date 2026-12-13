package com.flashsale.gateway.routing;

import com.flashsale.gateway.security.ProblemResponses;
import java.net.ConnectException;
import java.net.UnknownHostException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.cloud.gateway.route.Route;
import org.springframework.cloud.gateway.support.ServerWebExchangeUtils;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebExceptionHandler;
import reactor.core.publisher.Mono;

/**
 * Incident 017: a service the gateway can't reach (container stopped or restarting) is a temporary outage, not a
 * gateway bug. Spring's default error handler answered 500; this one answers 503 ProblemDetail + Retry-After.
 *
 * <p>"Can't reach" = in the cause chain:
 * <ul>
 *   <li>{@link ConnectException}: connection refused, and Netty's connect timeout (its ConnectTimeoutException is a
 *       ConnectException): failure drill 4 waited the 2 s connect-timeout per request;</li>
 *   <li>{@link UnknownHostException}: the service's name does not resolve (Docker's DNS drops a stopped container's
 *       name).</li>
 * </ul>
 * Nothing else changes: a response timeout stays 504, any other error stays 500.
 *
 * <p>Order -2: before Spring Boot's DefaultErrorWebExceptionHandler (-1), which would turn the error into a 500.
 */
@Component
@Order(-2)
class DownstreamUnavailableHandler implements WebExceptionHandler {

    /** A stopped service needs tens of seconds to restart (drill 4: ~51 s), so a little longer than the services' 1 s. */
    static final String RETRY_AFTER_SECONDS = "5";

    private static final Logger log = LoggerFactory.getLogger(DownstreamUnavailableHandler.class);

    private final ProblemResponses problems;

    DownstreamUnavailableHandler(ProblemResponses problems) {
        this.problems = problems;
    }

    @Override
    public Mono<Void> handle(ServerWebExchange exchange, Throwable ex) {
        if (!unreachable(ex) || exchange.getResponse().isCommitted()) {
            return Mono.error(ex); // not ours: the next handler decides
        }
        Route route = exchange.getAttribute(ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR);
        log.warn("Service unreachable (route {}): {} {} -> {}", route == null ? "-" : route.getId(),
                exchange.getRequest().getMethod(), exchange.getRequest().getPath(), ex.toString());
        exchange.getResponse().getHeaders().set(HttpHeaders.RETRY_AFTER, RETRY_AFTER_SECONDS);
        return problems.write(exchange.getRequest().getPath().value(), exchange.getResponse(),
                HttpStatus.SERVICE_UNAVAILABLE, "The service is temporarily unavailable, try again shortly");
    }

    static boolean unreachable(Throwable ex) {
        for (Throwable t = ex; t != null; t = t.getCause()) {
            if (t instanceof ConnectException || t instanceof UnknownHostException) {
                return true;
            }
        }
        return false;
    }
}
