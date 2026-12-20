package com.taca.checkout.integration;

import static org.junit.jupiter.api.Assertions.*;

import com.taca.checkout.platform.UuidV7;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

/** Opt-in smoke against isolated services and seeded test data. Reserves and releases stock. */
@EnabledIfEnvironmentVariable(named = "CHECKOUT_UPSTREAM_LIVE_TEST", matches = "true")
class UpstreamLiveIT {
    @Test void readSnapshotsQuoteAndReserve() {
        UUID buyer = id("BUYER"), address = id("ADDRESS"), shop = id("SHOP");
        String product = id("PRODUCT").toString(), sku = id("SKU").toString();
        String request = "phase4-live";
        CartClient cart = new CartClient(url("CART"), token("CART"));
        var snapshot = cart.read(buyer, null, request, null);
        assertFalse(snapshot.items().isEmpty());
        var item = snapshot.items().stream().filter(i -> i.skuId().equals(sku)).findFirst().orElseThrow();
        assertEquals(shop.toString(), item.shopId());
        var catalog = new CatalogClient(url("CATALOG"), "").product(product, sku, shop.toString(), request, null);
        assertEquals(Long.parseLong(required("CHECKOUT_LIVE_SKU_PRICE")), catalog.unitPrice());
        assertEquals(Integer.parseInt(required("CHECKOUT_LIVE_TAX_BPS")), catalog.taxRateBps());
        var auth = new AuthUserClient(url("AUTH"), token("AUTH"));
        var destination = auth.buyerAddress(buyer, address, request, null);
        var pickup = auth.pickup(shop, request, null);
        assertNull(destination.addressSnapshot().get("district"));
        assertTrue(pickup.codEnabled());
        var inventory = new InventoryClient(url("INVENTORY"), token("INVENTORY"));
        assertTrue(inventory.availability(List.of(sku), request, null).getFirst().availableQty() >= item.quantity());
        var shipment = new ShipmentClient(url("SHIPMENT"), token("SHIPMENT"), "MOCK", "test");
        assertTrue(shipment.quote(shop.toString(), pickup.addressSnapshot(), destination.addressSnapshot(),
                List.of(Map.of("sku_id", sku, "product_id", product, "title", catalog.title(), "quantity", item.quantity())),
                request, null) >= 0);
        String intent = UuidV7.generate().toString();
        var reservation = inventory.reserve(intent, Instant.now().plusSeconds(300),
                List.of(Map.of("sku_id", sku, "quantity", item.quantity())), "phase4-" + intent, request, null);
        var released = inventory.release(reservation.get("reservation_id").toString(), "PHASE4_SMOKE", request, null);
        assertEquals("RELEASED", released.get("status"));
    }

    private static UUID id(String name) { return UUID.fromString(required("CHECKOUT_LIVE_" + name + "_ID")); }
    private static String url(String name) { return required("CHECKOUT_" + name + "_BASE_URL"); }
    private static String token(String name) { return required("CHECKOUT_" + name + "_INTERNAL_TOKEN"); }
    private static String required(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) throw new IllegalStateException(name + " is required");
        return value;
    }
}
