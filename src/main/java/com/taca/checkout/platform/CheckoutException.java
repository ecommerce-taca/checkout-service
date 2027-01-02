package com.taca.checkout.platform;

import java.util.Map;
import org.springframework.http.HttpStatus;

public final class CheckoutException extends RuntimeException {
    private final String code;
    private final HttpStatus status;
    private final Map<String, Object> details;
    public CheckoutException(String code, HttpStatus status, String message) {
        this(code, status, message, Map.of());
    }
    public CheckoutException(String code, HttpStatus status, String message, Map<String, Object> details) {
        super(message);
        this.code = code;
        this.status = status;
        this.details = details == null ? Map.of() : Map.copyOf(details);
    }
    public String code() { return code; }
    public HttpStatus status() { return status; }
    public Map<String, Object> details() { return details; }
}
