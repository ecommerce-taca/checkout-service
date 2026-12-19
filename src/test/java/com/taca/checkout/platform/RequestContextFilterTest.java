package com.taca.checkout.platform;

import static org.junit.jupiter.api.Assertions.*;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import tools.jackson.databind.json.JsonMapper;

class RequestContextFilterTest {
    private final RequestContextFilter filter = new RequestContextFilter("internal-secret", "gateway-secret", new JsonMapper());

    @Test void internalTokenRequiredAndRequestIdPropagated() throws Exception {
        var request = new MockHttpServletRequest("GET", "/api/v1/internal/orders");
        request.addHeader("X-Request-ID", "req-123");
        var response = new MockHttpServletResponse();
        AtomicBoolean reached = new AtomicBoolean();
        filter.doFilter(request, response, (req, res) -> reached.set(true));
        assertEquals(401, response.getStatus());
        assertEquals("req-123", response.getHeader("X-Request-ID"));
        assertFalse(reached.get());
        assertFalse(response.getContentAsString().contains("internal-secret"));

        var authorized = new MockHttpServletRequest("GET", "/api/v1/internal/orders");
        authorized.addHeader("X-Internal-Service-Token", "internal-secret");
        filter.doFilter(authorized, new MockHttpServletResponse(), (req, res) -> reached.set(true));
        assertTrue(reached.get());
    }

    @Test void businessRoutesRequireTrustedGateway() throws Exception {
        var request = new MockHttpServletRequest("POST", "/api/v1/checkout");
        request.addHeader("X-User-ID", "forged");
        var response = new MockHttpServletResponse();
        filter.doFilter(request, response, (req, res) -> fail("untrusted request reached application"));
        assertEquals(401, response.getStatus());
        var gatewayRequest = new MockHttpServletRequest("POST", "/api/v1/checkout");
        gatewayRequest.addHeader("X-Gateway-Service-Token", "gateway-secret");
        gatewayRequest.addHeader("X-User-ID", UuidV7.generate().toString());
        filter.doFilter(gatewayRequest, new MockHttpServletResponse(), (req, res) ->
                assertNotNull(ActorContext.from((jakarta.servlet.http.HttpServletRequest) req).userId()));
    }
}
