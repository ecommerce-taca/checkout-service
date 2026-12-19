package com.taca.checkout.platform;

import java.util.UUID;
import jakarta.servlet.http.HttpServletRequest;

public record ActorContext(UUID userId, String roles, String permissions, String shopScope) {
    public static final String ATTRIBUTE = ActorContext.class.getName();
    public static ActorContext from(HttpServletRequest request) {
        Object value = request.getAttribute(ATTRIBUTE);
        if (value instanceof ActorContext actor) return actor;
        throw new CheckoutException("CHECKOUT_UNAUTHENTICATED",
                org.springframework.http.HttpStatus.UNAUTHORIZED, "Actor context missing");
    }
}
