package com.taca.checkout.integration;

import static org.junit.jupiter.api.Assertions.*;

import com.taca.checkout.platform.UuidV7;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

/** Opt-in test against a disposable Order database. Creates an actual order. */
@EnabledIfEnvironmentVariable(named = "CHECKOUT_ORDER_LIVE_TEST", matches = "true")
class OrderLiveIT {
    @Test void createReplayLookupAndFence() {
        String url = required("CHECKOUT_ORDER_BASE_URL");
        String token = required("CHECKOUT_ORDER_INTERNAL_TOKEN");
        OrderClient client = new OrderClient(url, token);
        String group = UuidV7.generate().toString();
        Map<String, Object> body = orderBody(group);
        var created = client.create(group, body, "phase4-live", null);
        assertEquals(group, created.get("checkout_group_id"));
        assertEquals(created, client.create(group, body, "phase4-live-replay", null));
        assertEquals(1, ((List<?>) client.lookup(group, "phase4-live-lookup", null).get("orders")).size());
        assertEquals("CREATED", client.abort(group, "phase4-live-abort", null).get("status"));

        String aborted = UuidV7.generate().toString();
        assertEquals("ABORTED", client.abort(aborted, "phase4-live-fence", null).get("status"));
        var failure = assertThrows(UpstreamHttp.UpstreamFailure.class,
                () -> client.create(aborted, orderBody(aborted), "phase4-live-late", null));
        assertEquals(409, failure.status());
        assertTrue(((List<?>) client.lookup(aborted, "phase4-live-empty", null).get("orders")).isEmpty());
    }

    private static Map<String, Object> orderBody(String group) {
        return Map.of("checkout_group_id", group,
                "buyer", Map.of("user_id", UuidV7.generate().toString(), "email", "checkout-smoke@example.com"),
                "payment_method", "VNPAY", "reservation_expires_at", Instant.now().plusSeconds(600).toString(),
                "address_snapshot", Map.of("recipient_name", "Smoke", "phone", "0900000000", "line1", "Test",
                        "ward", "Test ward", "province", "Test province"),
                "orders", List.of(Map.of("order_id", UuidV7.generate().toString(),
                        "reservation_id", UuidV7.generate().toString(),
                        "shop", Map.of("shop_id", UuidV7.generate().toString(), "shop_name", "Smoke shop"),
                        "items", List.of(Map.of("order_item_id", UuidV7.generate().toString(),
                                "product_id", UuidV7.generate().toString(), "sku_id", UuidV7.generate().toString(),
                                "title_snapshot", "Smoke item", "unit_price", 10000, "quantity", 1,
                                "line_total", 10000, "tax_rate_bps", 0, "tax_amount", 0, "discount_allocated", 0)),
                        "amounts", Map.of("subtotal", 10000, "shop_discount", 0, "platform_discount", 0,
                                "shipping_fee", 0, "freeship_discount", 0, "discount", 0, "tax", 0, "grand_total", 10000),
                        "applied_vouchers", List.of())));
    }

    private static String required(String key) {
        String value = System.getenv(key);
        if (value == null || value.isBlank()) throw new IllegalStateException(key + " is required");
        return value;
    }
}
