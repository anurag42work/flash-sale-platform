package com.flashsale.order.web;

import com.flashsale.common.db.DatabaseErrors;
import com.flashsale.order.catalog.CatalogUnavailableException;
import com.flashsale.order.catalog.OutOfStockException;
import com.flashsale.order.catalog.UnknownProductException;
import com.flashsale.order.idempotency.IdempotencyKeyInProgressException;
import com.flashsale.order.idempotency.IdempotencyKeyReusedException;
import com.flashsale.order.idempotency.InvalidIdempotencyKeyException;
import com.flashsale.order.order.OrderNotFoundException;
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

/** All errors as RFC 7807 ProblemDetail. */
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

    @ExceptionHandler(UnauthenticatedException.class)
    ProblemDetail unauthenticated(UnauthenticatedException ex) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.UNAUTHORIZED, ex.getMessage());
    }

    @ExceptionHandler(OrderNotFoundException.class)
    ProblemDetail notFound(OrderNotFoundException ex) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.NOT_FOUND, ex.getMessage());
    }

    @ExceptionHandler(OutOfStockException.class)
    ProblemDetail outOfStock(OutOfStockException ex) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT, ex.getMessage());
        problem.setProperty("code", "OUT_OF_STOCK");
        problem.setProperty("productId", ex.getProductId());
        return problem;
    }

    /** 422: the request is well-formed but refers to a product that does not exist. */
    @ExceptionHandler(UnknownProductException.class)
    ProblemDetail unknownProduct(UnknownProductException ex) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(HttpStatus.UNPROCESSABLE_ENTITY, ex.getMessage());
        problem.setProperty("productId", ex.getProductId());
        return problem;
    }

    @ExceptionHandler(InvalidIdempotencyKeyException.class)
    ProblemDetail invalidIdempotencyKey(InvalidIdempotencyKeyException ex) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, ex.getMessage());
    }

    /** 409 with a code, so a client can tell "retry later" apart from OUT_OF_STOCK. */
    @ExceptionHandler(IdempotencyKeyInProgressException.class)
    ProblemDetail idempotencyKeyInProgress(IdempotencyKeyInProgressException ex) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT, ex.getMessage());
        problem.setProperty("code", "IDEMPOTENCY_KEY_IN_PROGRESS");
        return problem;
    }

    @ExceptionHandler(IdempotencyKeyReusedException.class)
    ProblemDetail idempotencyKeyReused(IdempotencyKeyReusedException ex) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(HttpStatus.UNPROCESSABLE_ENTITY, ex.getMessage());
        problem.setProperty("code", "IDEMPOTENCY_KEY_REUSED");
        return problem;
    }

    @ExceptionHandler(CatalogUnavailableException.class)
    ProblemDetail catalogUnavailable(CatalogUnavailableException ex) {
        log.warn("Catalog call failed: {}", ex.getCause().toString());
        return ProblemDetail.forStatusAndDetail(HttpStatus.SERVICE_UNAVAILABLE,
                "Catalog service is unavailable, try again later");
    }

    /**
     * Last resort for anything not handled above. A temporary database problem is not a bug, so it is checked first,
     * whatever the exception's wrapper type (CannotCreateTransactionException, JpaSystemException, ...: the same
     * failure arrives wrapped differently depending on where it hits):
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
