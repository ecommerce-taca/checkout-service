package com.taca.checkout.platform;

import java.util.Map;
import org.slf4j.MDC;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@RestControllerAdvice
public class ApiExceptionHandler {
    @ExceptionHandler(CheckoutException.class)
    public ResponseEntity<Map<String, ApiError>> business(CheckoutException exception) {
        return ResponseEntity.status(exception.status()).body(Map.of("error",
                new ApiError(exception.code(), exception.getMessage(), Map.of(), traceId())));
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
