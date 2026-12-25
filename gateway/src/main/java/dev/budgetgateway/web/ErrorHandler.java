package dev.budgetgateway.web;

import jakarta.servlet.http.HttpServletResponse;
import java.util.LinkedHashMap;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.RecoverableDataAccessException;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.web.ErrorResponse;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

/** Turns every failure into an OpenAI-style error body. */
@RestControllerAdvice
class ErrorHandler {
    private static final Logger log = LoggerFactory.getLogger(ErrorHandler.class);

    @ExceptionHandler
    ResponseEntity<?> api(ApiException e, HttpServletResponse response) {
        if (response.isCommitted()) {
            return null;
        }
        var reply = ResponseEntity.status(e.status());
        if (e.requestId() != null) {
            reply.header(Headers.REQUEST_ID, e.requestId().toString());
        }
        if (e.retryAfterSeconds() != null) {
            reply.header("Retry-After", e.retryAfterSeconds().toString());
        }
        Map<String, Object> error = new LinkedHashMap<>();
        error.put("message", e.getMessage());
        error.put("code", e.code());
        if (e.requestId() != null) {
            error.put("request_id", e.requestId());
        }
        return reply.body(Map.of("error", error));
    }

    /** Without the database we cannot check budgets, so we do not spend. */
    @ExceptionHandler({DataAccessResourceFailureException.class, RecoverableDataAccessException.class,
            CannotCreateTransactionException.class, TransactionSystemException.class})
    ResponseEntity<?> databaseDown(Exception e, HttpServletResponse response) {
        log.error("Database unavailable: {}", e.getClass().getSimpleName());
        return api(new ApiException(503, "database_unavailable", "Budgets cannot be checked right now"), response);
    }

    // The parser's own message can quote the body, so it is neither returned nor logged.
    @ExceptionHandler({HttpMessageNotReadableException.class, MethodArgumentTypeMismatchException.class})
    ResponseEntity<?> unreadable(Exception e, HttpServletResponse response) {
        return api(ApiException.badRequest("The request could not be read"), response);
    }

    @ExceptionHandler
    ResponseEntity<?> other(Exception e, HttpServletResponse response) {
        if (e instanceof ErrorResponse known) {
            int status = known.getStatusCode().value();
            return api(new ApiException(status, "http_" + status,
                    String.valueOf(known.getBody().getTitle())), response);
        }
        log.error("Unexpected error", e);
        return api(new ApiException(500, "internal_error", "Something went wrong"), response);
    }
}
