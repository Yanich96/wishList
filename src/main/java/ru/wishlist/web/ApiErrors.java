package ru.wishlist.web;

import java.util.Map;

import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.server.ResponseStatusException;

import ru.wishlist.contract.DomainException;

@RestControllerAdvice
public class ApiErrors {
    private static final Logger LOG = LoggerFactory.getLogger(ApiErrors.class);
    @ExceptionHandler(DomainException.class)
    ResponseEntity<Map<String, String>> domain(DomainException exception) {
        LOG.warn("domain_error code={}", exception.code());
        HttpStatus status = switch (exception.code()) {
            case VALIDATION, EXPIRATION_BEFORE_OCCASION -> HttpStatus.BAD_REQUEST;
            case NOT_FOUND -> HttpStatus.NOT_FOUND;
            case FORBIDDEN, SESSION_MISMATCH -> HttpStatus.FORBIDDEN;
            case INVALID_CODE -> HttpStatus.UNAUTHORIZED;
            case EXPIRED -> HttpStatus.GONE;
            case RATE_LIMITED, ATTEMPTS_EXHAUSTED -> HttpStatus.TOO_MANY_REQUESTS;
            case DELIVERY_FAILED -> HttpStatus.SERVICE_UNAVAILABLE;
            default -> HttpStatus.CONFLICT;
        };
        return ResponseEntity.status(status).body(Map.of("code", exception.code().name()));
    }

    @ExceptionHandler({HttpMessageNotReadableException.class, MethodArgumentTypeMismatchException.class})
    ResponseEntity<Map<String, String>> malformed(Exception exception) {
        return ResponseEntity.badRequest().body(Map.of("code", "INVALID_REQUEST"));
    }

    @ExceptionHandler(ResponseStatusException.class)
    ResponseEntity<Map<String, String>> status(ResponseStatusException exception) {
        return ResponseEntity.status(exception.getStatusCode()).body(Map.of(
                "code", exception.getReason() == null ? "REQUEST_FAILED" : exception.getReason()
        ));
    }

    @ExceptionHandler(Exception.class)
    ResponseEntity<Map<String, String>> unexpected(Exception exception, HttpServletRequest request) {
        Object requestId = request.getAttribute("requestId");
        if (exception instanceof org.springframework.web.ErrorResponse error) {
            LOG.warn("http_error status={} error_type={}", error.getStatusCode().value(), exception.getClass().getSimpleName());
            return ResponseEntity.status(error.getStatusCode()).body(Map.of("code", "REQUEST_FAILED"));
        }
        LOG.error("unexpected_error diagnostics=\n{}", SafeDiagnostics.stack(exception));
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(Map.of(
                "code", "INTERNAL_ERROR", "requestId", requestId == null ? "unavailable" : requestId.toString()));
    }
}
