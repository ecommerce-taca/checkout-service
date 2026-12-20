package com.taca.checkout.platform;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Map;
import java.util.UUID;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import tools.jackson.databind.ObjectMapper;

@Component("checkoutRequestContextFilter")
public class RequestContextFilter extends OncePerRequestFilter {
    private final byte[] internalToken;
    private final byte[] gatewayToken;
    private final ObjectMapper json;

    public RequestContextFilter(@Value("${checkout.security.internal-token:}") String internalToken,
            @Value("${checkout.security.gateway-token:}") String gatewayToken, ObjectMapper json) {
        this.internalToken = internalToken.getBytes(StandardCharsets.UTF_8);
        this.gatewayToken = gatewayToken.getBytes(StandardCharsets.UTF_8);
        this.json = json;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String rawId = request.getHeader("X-Request-ID");
        String requestId = rawId == null || !rawId.matches("[A-Za-z0-9._:-]{1,64}")
                ? UUID.randomUUID().toString() : rawId;
        String traceparent = request.getHeader("traceparent");
        String traceId = validTrace(traceparent) ? traceparent.substring(3, 35) : "";
        response.setHeader("X-Request-ID", requestId);
        request.setAttribute("checkout.request_id", requestId);
        try (MDC.MDCCloseable ignored = MDC.putCloseable("request_id", requestId)) {
            MDC.put("trace_id", traceId);
            String path = request.getRequestURI();
            if (path.startsWith("/actuator/") && !trusted(internalToken, request.getHeader("X-Internal-Service-Token"))) {
                reject(response, "CHECKOUT_UNAUTHENTICATED", traceId, 401);
                return;
            }
            if ((path.startsWith("/api/v1/internal/") || path.startsWith("/internal/")) && !trusted(internalToken, request.getHeader("X-Internal-Service-Token"))) {
                reject(response, "CHECKOUT_UNAUTHENTICATED", traceId, 401);
                return;
            }
            if (path.startsWith("/api/v1/") && !path.startsWith("/api/v1/internal/")
                    && !trusted(gatewayToken, request.getHeader("X-Gateway-Service-Token"))) {
                reject(response, "CHECKOUT_UNAUTHENTICATED", traceId, 401);
                return;
            }
            if (path.startsWith("/api/v1/") && !path.startsWith("/api/v1/internal/")) {
                String userId = request.getHeader("X-User-ID");
                boolean publicVoucherList = "GET".equals(request.getMethod()) && "/api/v1/vouchers".equals(path);
                if ((userId == null || userId.isBlank()) && !publicVoucherList) {
                    reject(response, "CHECKOUT_UNAUTHENTICATED", traceId, 401);
                    return;
                }
                if (userId != null && !userId.isBlank()) {
                    try {
                        request.setAttribute(ActorContext.ATTRIBUTE, new ActorContext(
                                UuidV7.require(UUID.fromString(userId)),
                                request.getHeader("X-User-Roles"), request.getHeader("X-User-Permissions"),
                                request.getHeader("X-User-Shop-Scope")));
                    } catch (IllegalArgumentException exception) {
                        reject(response, "CHECKOUT_UNAUTHENTICATED", traceId, 401);
                        return;
                    }
                }
            }
            chain.doFilter(request, response);
        } finally {
            MDC.remove("trace_id");
        }
    }

    private static boolean trusted(byte[] expected, String supplied) {
        return expected.length > 0 && supplied != null &&
                MessageDigest.isEqual(expected, supplied.getBytes(StandardCharsets.UTF_8));
    }

    public static boolean validTrace(String value) {
        return value!=null && value.matches("00-[0-9a-f]{32}-[0-9a-f]{16}-[0-9a-f]{2}")
                && !value.substring(3,35).equals("0".repeat(32)) && !value.substring(36,52).equals("0".repeat(16));
    }
    private void reject(HttpServletResponse response, String code, String traceId, int status) throws IOException {
        response.setStatus(status);
        response.setContentType("application/json");
        response.getWriter().write(json.writeValueAsString(Map.of("error",
                new ApiError(code, "Authentication required", Map.of(), traceId))));
    }
}
