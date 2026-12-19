package com.flashsale.catalog.web;

import com.flashsale.catalog.inventory.OutOfStockException;
import com.flashsale.catalog.inventory.ReservationClosedException;
import com.flashsale.catalog.product.DuplicateSkuException;
import com.flashsale.catalog.product.ProductNotFoundException;
import com.flashsale.common.db.DatabaseErrors;
import java.util.Map;
import java.util.TreeMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

/**
 * All errors as RFC 7807 ProblemDetail. The base class covers Spring MVC errors (malformed JSON, invalid
 * request parameters such as size=500, wrong path variable type).
 */
@RestControllerAdvice
class ApiExceptionHandler extends ResponseEntityExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(ApiExceptionHandler.class);

    @Override
    protected ResponseEntity<Object> handleMethodArgumentNotValid(
            MethodArgumentNotValidException ex, HttpHeaders headers, HttpStatusCode status, WebRequest request) {
        Map<String, String> errors = new TreeMap<>();
        ex.getBindingResult().getFieldErrors()
                .forEach(error -> errors.putIfAbsent(error.getField(), error.getDefaultMessage()));
        ProblemDetail problem = ex.getBody();
        problem.setProperty("errors", errors);
        return handleExceptionInternal(ex, problem, headers, status, request);
    }

    @ExceptionHandler(ProductNotFoundException.class)
    ProblemDetail notFound(ProductNotFoundException ex) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.NOT_FOUND, ex.getMessage());
    }

    @ExceptionHandler(DuplicateSkuException.class)
    ProblemDetail duplicateSku(DuplicateSkuException ex) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT, ex.getMessage());
    }

    /** "code" lets callers (order-service) tell out-of-stock apart from other conflicts. */
    @ExceptionHandler(OutOfStockException.class)
    ProblemDetail outOfStock(OutOfStockException ex) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT, ex.getMessage());
        problem.setProperty("code", "OUT_OF_STOCK");
        problem.setProperty("productId", ex.getProductId());
        return problem;
    }

    /** 410, not 409: order-service reads 409 as "out of stock", which this is not (incident 015). */
    @ExceptionHandler(ReservationClosedException.class)
    ProblemDetail reservationClosed(ReservationClosedException ex) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(HttpStatus.GONE, ex.getMessage());
        problem.setProperty("code", "RESERVATION_CLOSED");
        return problem;
    }

    @ExceptionHandler(UnauthenticatedException.class)
    ProblemDetail unauthenticated(UnauthenticatedException ex) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.UNAUTHORIZED, ex.getMessage());
    }

    @ExceptionHandler(ForbiddenException.class)
    ProblemDetail forbidden(ForbiddenException ex) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.FORBIDDEN, ex.getMessage());
    }

    @ExceptionHandler(BadRequestException.class)
    ProblemDetail badRequest(BadRequestException ex) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, ex.getMessage());
    }

    /**
     * Last resort for anything not handled above. A temporary database problem is not a bug, so it is checked first,
     * whatever the exception's wrapper type: the same failure arrives as CannotCreateTransactionException (a
     * @Transactional method starts), CannotGetJdbcConnectionException (JdbcClient: inventory reserve/release),
     * DataAccessResourceFailureException or JpaSystemException (a Spring Data repository called without an outer
     * transaction: product reads since incident 009).
     * <ul>
     *   <li>pool busy (incident 008): no connection free within Hikari's connection-timeout → 503 SERVICE_BUSY;</li>
     *   <li>connection lost (incident 017): the database restarted or the connection died under the request
     *       → 503 SERVICE_UNAVAILABLE.</li>
     * </ul>
     * Both with Retry-After and one log line without a stack trace (under load this fires many times a second;
     * Hikari's metrics show the details). Anything else is a bug: logged with the stack trace, 500, and the client
     * gets a ProblemDetail without internal details (no exception message, host names or SQL).
     */
    @ExceptionHandler(Exception.class)
    ResponseEntity<ProblemDetail> unexpected(Exception ex) {
        if (DatabaseErrors.poolTimedOut(ex)) {
            log.warn("No database connection available: {}", ex.getMessage());
            return unavailable("SERVICE_BUSY", "The service is busy, try again shortly");
        }
        if (DatabaseErrors.connectionLost(ex)) {
            log.warn("Database connection lost: {} (root cause: {})", ex.getMessage(), rootCause(ex));
            return unavailable("SERVICE_UNAVAILABLE", "The service is temporarily unavailable, try again shortly");
        }
        log.error("Unexpected error", ex);
        return ResponseEntity.internalServerError().body(ProblemDetail.forStatusAndDetail(
                HttpStatus.INTERNAL_SERVER_ERROR, "Unexpected error, please try again later"));
    }

    private static ResponseEntity<ProblemDetail> unavailable(String code, String detail) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(HttpStatus.SERVICE_UNAVAILABLE, detail);
        problem.setProperty("code", code);
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).header(HttpHeaders.RETRY_AFTER, "1").body(problem);
    }

    private static String rootCause(Throwable ex) {
        Throwable t = ex;
        while (t.getCause() != null) {
            t = t.getCause();
        }
        return t.toString();
    }
}
