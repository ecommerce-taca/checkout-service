package com.taca.checkout.platform;

import java.util.Map;
import org.slf4j.MDC;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.servlet.resource.NoResourceFoundException;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MissingServletRequestParameterException;

@RestControllerAdvice
public class ApiExceptionHandler {
    @ExceptionHandler({HttpMessageNotReadableException.class, MissingServletRequestParameterException.class})
    public ResponseEntity<Map<String, ApiError>> invalidInput(Exception exception) {
        return ResponseEntity.badRequest().body(Map.of("error",
                new ApiError("CHECKOUT_INVALID_INPUT","Invalid request",Map.of(),traceId())));
    }
    @ExceptionHandler(CheckoutException.class)
    public ResponseEntity<Map<String, ApiError>> business(CheckoutException exception) {
        return ResponseEntity.status(exception.status()).body(Map.of("error",
                new ApiError(exception.code(), exception.getMessage(), exception.details(), traceId())));
    }
    @ExceptionHandler(NoResourceFoundException.class)
    public ResponseEntity<Map<String, ApiError>> missingRoute(NoResourceFoundException exception) {
        return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("error",
                new ApiError("CHECKOUT_ROUTE_NOT_FOUND", "Route not found", Map.of(), traceId())));
    }
    @ExceptionHandler(Exception.class)
    public ResponseEntity<Map<String, ApiError>> unexpected(Exception exception) {
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(Map.of("error",
                new ApiError("CHECKOUT_INTERNAL_ERROR", "Internal error", Map.of(), traceId())));
    }
    private static String traceId() {
        String trace = MDC.get("trace_id");
        return trace == null ? "" : trace;
    }
}
