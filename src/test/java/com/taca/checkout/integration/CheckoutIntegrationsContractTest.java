package com.taca.checkout.integration;

import static org.junit.jupiter.api.Assertions.*;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.taca.checkout.platform.CheckoutException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class CheckoutIntegrationsContractTest {
    private HttpServer server;
    private volatile String path,body,token,key,requestId,trace;
    private volatile String response="{\"data\":{}}";
    private volatile int status=200;
    private volatile boolean inventoryFixture;
    private volatile long delayMs;
    private final tools.jackson.databind.ObjectMapper json=new tools.jackson.databind.ObjectMapper();
    @BeforeEach void start() throws Exception {
        server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        server.createContext("/",this::respond); server.start();
    }
    @AfterEach void stop() { server.stop(0); }
    private String base() { return "http://127.0.0.1:"+server.getAddress().getPort(); }
    private void respond(HttpExchange exchange) throws java.io.IOException {
        path=exchange.getRequestURI().toString(); body=new String(exchange.getRequestBody().readAllBytes(),StandardCharsets.UTF_8);
        token=exchange.getRequestHeaders().getFirst("X-Internal-Service-Token");
        key=exchange.getRequestHeaders().getFirst("Idempotency-Key");
        requestId=exchange.getRequestHeaders().getFirst("X-Request-ID");
        trace=exchange.getRequestHeaders().getFirst("traceparent");
        if (inventoryFixture) {
            String ids=java.net.URLDecoder.decode(exchange.getRequestURI().getRawQuery().substring("sku_ids=".length()),StandardCharsets.UTF_8);
            StringBuilder payload=new StringBuilder("[");
            for (String id:ids.split(",")) { if (payload.length()>1) payload.append(','); payload.append("{\"sku_id\":\"").append(id).append("\",\"available_qty\":2,\"status\":\"ACTIVE\"}"); }
            response="{\"data\":"+payload+"]}";
        }
        if (delayMs>0) try { Thread.sleep(delayMs); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        byte[] bytes=response.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type","application/json");
        exchange.sendResponseHeaders(status,bytes.length);
        try (var out=exchange.getResponseBody()) { out.write(bytes); }
    }
    private void data(String payload) { response="{\"data\":"+payload+",\"meta\":{\"request_id\":\"req\"}}"; }

    @Test void authAddressTwoLevelsAndPickup() {
        UUID buyer=UUID.randomUUID(), address=UUID.randomUUID(), shop=UUID.randomUUID();
        data("{\"buyer_user_id\":\""+buyer+"\",\"address_id\":\""+address+"\",\"buyer_email\":\"a@example.com\",\"address_snapshot\":{\"recipient_name\":\"A\",\"phone\":\"1\",\"line1\":\"L\",\"ward\":\"W\",\"province\":\"P\",\"district\":null}}");
        AuthUserClient client=new AuthUserClient(base(),"auth-secret");
        var result=client.buyerAddress(buyer,address,"req-1","00-aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa-bbbbbbbbbbbbbbbb-01");
        assertNull(result.addressSnapshot().get("district"));
        assertEquals("/api/v1/internal/checkout-buyers/"+buyer+"/addresses/"+address,path);
        assertEquals("auth-secret",token); assertEquals("req-1",requestId); assertNotNull(trace);
        data("{\"shop_id\":\""+shop+"\",\"contact_name\":\"B\",\"contact_phone\":\"123\",\"cod_enabled\":false,\"address\":{\"line1\":\"L\",\"ward\":\"W\",\"province\":\"P\",\"district\":null}}");
        var pickup=client.pickup(shop,"req-2",null);
        assertFalse(pickup.codEnabled()); assertEquals("123",pickup.addressSnapshot().get("phone"));
        assertEquals("/api/v1/internal/shops/"+shop+"/pickup-address",path);
        status=404;
        assertEquals("CHECKOUT_ADDRESS_INVALID",assertThrows(CheckoutException.class,
                ()->client.buyerAddress(buyer,address,"req",null)).code());
    }
    @Test void catalogUsesSkuPriceAndRequiresVat() {
        data("{\"product_id\":\"p\",\"status\":\"ACTIVE\",\"title\":\"Shirt\",\"tax_rate_bps\":1000,\"shop\":{\"shop_id\":\"s\",\"name\":\"Store\"},\"price\":{\"sale_price\":100},\"attributes\":[{\"key\":\"color\",\"label\":\"Màu\"}],\"skus\":[{\"sku_id\":\"sku\",\"seller_sku\":\"X\",\"price\":{\"sale_price\":90,\"currency\":\"VND\"},\"attributes\":{\"color\":\"black\"}}]}");
        CatalogClient client=new CatalogClient(base(),"");
        assertEquals(90,client.product("p","sku","s","r",null).unitPrice());
        assertEquals("Màu: black",client.product("p","sku","s","r",null).variantLabel());
        assertEquals("/api/v1/products/p",path);
        data("{\"product_id\":\"p\",\"status\":\"ACTIVE\",\"title\":\"Shirt\",\"tax_rate_bps\":null,\"shop\":{\"shop_id\":\"s\",\"name\":\"Store\"},\"skus\":[]}");
        assertEquals("CHECKOUT_DEPENDENCY_UNAVAILABLE",assertThrows(CheckoutException.class,()->client.product("p","sku","s","r",null)).code());
    }
    @Test void catalogParsesOptionalShippingDimensionsAndRejectsInvalidOrPartial() {
        data("{\"product_id\":\"p\",\"status\":\"ACTIVE\",\"title\":\"Box\",\"tax_rate_bps\":1000,\"shop\":{\"shop_id\":\"s\",\"name\":\"Store\"},\"skus\":[{\"sku_id\":\"sku\",\"seller_sku\":\"X\",\"price\":{\"sale_price\":90,\"currency\":\"VND\"},\"attributes\":{},\"weight_gram\":500,\"length_mm\":200,\"width_mm\":150,\"height_mm\":100}]}");
        CatalogClient client=new CatalogClient(base(),"");
        var full=client.product("p","sku","s","r",null);
        assertEquals(500,full.weightGram());
        assertEquals(200,full.lengthMm());
        assertEquals(150,full.widthMm());
        assertEquals(100,full.heightMm());

        data("{\"product_id\":\"p\",\"status\":\"ACTIVE\",\"title\":\"Digital\",\"tax_rate_bps\":0,\"shop\":{\"shop_id\":\"s\",\"name\":\"Store\"},\"skus\":[{\"sku_id\":\"sku\",\"seller_sku\":\"X\",\"price\":{\"sale_price\":90,\"currency\":\"VND\"},\"attributes\":{},\"weight_gram\":0,\"length_mm\":null,\"width_mm\":null,\"height_mm\":null}]}");
        var zeroWeight=client.product("p","sku","s","r",null);
        assertEquals(0,zeroWeight.weightGram());
        assertNull(zeroWeight.lengthMm());

        data("{\"product_id\":\"p\",\"status\":\"ACTIVE\",\"title\":\"Partial\",\"tax_rate_bps\":0,\"shop\":{\"shop_id\":\"s\",\"name\":\"Store\"},\"skus\":[{\"sku_id\":\"sku\",\"seller_sku\":\"X\",\"price\":{\"sale_price\":90,\"currency\":\"VND\"},\"attributes\":{},\"length_mm\":200,\"width_mm\":100}]}");
        assertEquals("CHECKOUT_DEPENDENCY_UNAVAILABLE",assertThrows(CheckoutException.class,()->client.product("p","sku","s","r",null)).code());

        data("{\"product_id\":\"p\",\"status\":\"ACTIVE\",\"title\":\"Negative\",\"tax_rate_bps\":0,\"shop\":{\"shop_id\":\"s\",\"name\":\"Store\"},\"skus\":[{\"sku_id\":\"sku\",\"seller_sku\":\"X\",\"price\":{\"sale_price\":90,\"currency\":\"VND\"},\"attributes\":{},\"weight_gram\":-10}]}");
        assertEquals("CHECKOUT_DEPENDENCY_UNAVAILABLE",assertThrows(CheckoutException.class,()->client.product("p","sku","s","r",null)).code());
    }
    @Test void inventoryBatchesAtOneHundred() {
        inventoryFixture=true;
        InventoryClient client=new InventoryClient(base(),"inventory-secret");
        List<String> ids=new ArrayList<>(); for (int i=0;i<101;i++) ids.add("sku-"+i);
        assertEquals(101,client.availability(ids,"r",null).size());
        assertEquals("inventory-secret",token);
        assertTrue(path.startsWith("/internal/inventory/availability?sku_ids="));
        inventoryFixture=false;
        data("{\"reservation_id\":\"reservation\",\"status\":\"RESERVED\"}");
        client.reserve("intent",Instant.now().plusSeconds(60),List.of(Map.of("sku_id","sku","quantity",2)),"key","r",null);
        assertEquals("/internal/inventory/reservations",path); assertEquals("key",key);
        assertTrue(body.contains("\"order_intent_id\":\"intent\""));
        response="{\"error\":{\"code\":\"INVENTORY_STOCK_INSUFFICIENT\"}}"; status=409;
        assertEquals("CHECKOUT_STOCK_UNAVAILABLE",assertThrows(CheckoutException.class,
                ()->client.reserve("intent",Instant.now().plusSeconds(60),List.of(Map.of("sku_id","sku","quantity",2)),"key","r",null)).code());
        status=200; data("{\"reservation_id\":\"reservation\",\"status\":\"RELEASED\"}");
        client.release("reservation","reason","r",null);
        assertEquals("/internal/inventory/reservations/reservation/release",path);
        assertEquals("release-reservation",key);
    }
    @Test void inventoryMissingSkuIsUnavailableStockButWrongEndpointRemainsDependencyFailure() {
        InventoryClient client=new InventoryClient(base(),"inventory-secret");
        status=404;
        response="{\"error\":{\"code\":\"INVENTORY_SKU_NOT_FOUND\",\"message\":\"SKU not found\"}}";
        var result=client.availability(List.of("missing-sku"),"request-1",null);
        assertEquals(List.of(new InventoryClient.Availability("missing-sku",0,"MISSING")),result);

        response="{\"message\":\"No route matched with those values\"}";
        var failure=assertThrows(CheckoutException.class,
                ()->client.availability(List.of("missing-sku"),"request-1",null));
        assertEquals("CHECKOUT_DEPENDENCY_UNAVAILABLE",failure.code());

        status=200;
        data("[{\"sku_id\":\"missing-sku\",\"available_qty\":-1,\"status\":\"ACTIVE\"}]");
        assertEquals("CHECKOUT_DEPENDENCY_UNAVAILABLE",assertThrows(CheckoutException.class,
                ()->client.availability(List.of("missing-sku"),"request-1",null)).code());
    }
    @Test void shipmentRequiresFeeAndFullItems() {
        data("{\"fee\":20000,\"currency\":\"VND\",\"carrier\":\"MOCK\",\"quote_expires_at\":\"2099-01-01T00:00:00Z\"}");
        ShipmentClient client=new ShipmentClient(base(),"ship-secret","MOCK","test");
        long fee=client.quote("shop",Map.of("line1","from"),Map.of("line1","to"),
                List.of(Map.of("sku_id","sku","product_id","product","title","Item","quantity",2)),"r",null);
        assertEquals(20000,fee); assertEquals("/api/v1/internal/shipping/quote",path);
        assertTrue(body.contains("\"title\":\"Item\"")); assertEquals("ship-secret",token);
        data("{\"fee\":null,\"currency\":\"VND\"}");
        assertEquals("CHECKOUT_DEPENDENCY_UNAVAILABLE",assertThrows(CheckoutException.class,()->client.quote("shop",Map.of("line1","from"),Map.of("line1","to"),List.of(Map.of("sku_id","sku","product_id","product","title","Item","quantity",2)),"r",null)).code());

        data("{\"available\":false,\"fee\":null,\"currency\":null,\"unavailable_reason\":\"PARCEL_DATA_MISSING\",\"missing_sku_ids\":[\"sku\"],\"missing_actual_weight_sku_ids\":[\"sku-w\"],\"missing_dimensions_sku_ids\":[\"sku-d\"]}");
        var missingParcel=assertThrows(CheckoutException.class,()->client.quote("shop",Map.of("line1","from"),Map.of("line1","to"),List.of(Map.of("sku_id","sku","product_id","product","title","Item","quantity",1)),"r",null));
        assertEquals("CHECKOUT_PARCEL_DATA_MISSING",missingParcel.code());
        assertEquals(409,missingParcel.status().value());
        assertEquals(List.of("sku"),missingParcel.details().get("missing_sku_ids"));
        assertEquals(List.of("sku-w"),missingParcel.details().get("missing_actual_weight_sku_ids"));
        assertEquals(List.of("sku-d"),missingParcel.details().get("missing_dimensions_sku_ids"));

        data("{\"available\":false,\"unavailable_reason\":\"CARRIER_UNAVAILABLE\"}");
        assertEquals("CHECKOUT_CARRIER_UNAVAILABLE",assertThrows(CheckoutException.class,()->client.quote("shop",Map.of("line1","from"),Map.of("line1","to"),List.of(Map.of("sku_id","sku","product_id","product","title","Item","quantity",1)),"r",null)).code());

        data("{\"available\":false,\"unavailable_reason\":\"ADAPTER_NOT_CONFIGURED\"}");
        assertEquals("CHECKOUT_CARRIER_NOT_CONFIGURED",assertThrows(CheckoutException.class,()->client.quote("shop",Map.of("line1","from"),Map.of("line1","to"),List.of(Map.of("sku_id","sku","product_id","product","title","Item","quantity",1)),"r",null)).code());

        status=409;
        response="{\"error\":{\"code\":\"SHIPMENT_PARCEL_DATA_MISSING\",\"details\":{\"unavailable_reason\":\"PARCEL_DATA_MISSING\",\"missing_sku_ids\":[\"sku-1\"],\"missing_actual_weight_sku_ids\":[\"sku-w\"],\"missing_dimensions_sku_ids\":[\"sku-d\"],\"internal_secret\":\"must-not-leak\"}}}";
        var errParcel=assertThrows(CheckoutException.class,()->client.quote("shop",Map.of("line1","from"),Map.of("line1","to"),List.of(Map.of("sku_id","sku-1","product_id","product","title","Item","quantity",1)),"r",null));
        assertEquals("CHECKOUT_PARCEL_DATA_MISSING",errParcel.code());
        assertEquals(List.of("sku-1"),errParcel.details().get("missing_sku_ids"));
        assertEquals(List.of("sku-w"),errParcel.details().get("missing_actual_weight_sku_ids"));
        assertEquals(List.of("sku-d"),errParcel.details().get("missing_dimensions_sku_ids"));
        assertFalse(errParcel.details().containsKey("internal_secret"));

        response="{\"error\":{\"code\":\"SHIPMENT_PARCEL_DATA_MISSING\"}}";
        var errParcelNoDetails=assertThrows(CheckoutException.class,()->client.quote("shop",Map.of("line1","from"),Map.of("line1","to"),List.of(Map.of("sku_id","sku-1","product_id","product","title","Item","quantity",1)),"r",null));
        assertEquals("CHECKOUT_PARCEL_DATA_MISSING",errParcelNoDetails.code());
        assertTrue(errParcelNoDetails.details().isEmpty());
    }
    @Test void orderCreateLookupAbortAndStatusMapping() {
        OrderClient client=new OrderClient(base(),"order-secret");
        data("{\"checkout_group_id\":\"g\",\"orders\":[]}");
        client.create("g",Map.of("checkout_group_id","g","orders",List.of()),"r",null);
        assertEquals("g",key); assertEquals("order-secret",token); assertEquals("/internal/orders",path);
        client.lookup("g","r",null); assertEquals("/internal/orders?checkout_group_id=g",path);
        data("{\"checkout_group_id\":\"g\",\"status\":\"ABORTED\"}");
        assertEquals("ABORTED",client.abort("g","r",null).get("status"));
        assertEquals("/internal/orders/checkout-groups/g/abort",path);
        status=409;
        assertEquals(409,assertThrows(UpstreamHttp.UpstreamFailure.class,()->client.create("g",Map.of("checkout_group_id","g"),"r",null)).status());
        status=503;
        assertEquals("CHECKOUT_DEPENDENCY_UNAVAILABLE",assertThrows(CheckoutException.class,()->client.lookup("g","r",null)).code());
        status=401;
        assertEquals("CHECKOUT_DEPENDENCY_UNAVAILABLE",assertThrows(CheckoutException.class,()->client.lookup("g","r",null)).code());
        status=200; delayMs=5000;
        assertEquals("CHECKOUT_DEPENDENCY_UNAVAILABLE",assertThrows(CheckoutException.class,()->client.lookup("g","r",null)).code());
    }
    @Test void cartKeepsExactItemRevision() {
        UUID buyer=UUID.randomUUID();
        data("{\"cart_id\":\"cart\",\"buyer_user_id\":\""+buyer+"\",\"items\":[{\"item_id\":\"i\",\"product_id\":\"p\",\"sku_id\":\"sku\",\"shop_id\":\"s\",\"quantity\":2,\"item_revision\":7,\"unit_price_snapshot\":99}]}");
        CartClient client=new CartClient(base(),"cart-secret");
        CartClient.Cart cart=client.read(buyer,null,"r",null);
        assertEquals("/api/v1/internal/carts/"+buyer,path); assertEquals(7,cart.items().getFirst().itemRevision());
        data("{\"cart_id\":\"cart\",\"removed_item_ids\":[\"i\"]}");
        client.checkedOut(buyer,cart,"group","r",null);
        assertEquals("/api/v1/internal/carts/"+buyer+"/checked-out",path);
        assertTrue(body.contains("\"expected_item_revisions\":{\"i\":7}"));
        data("{\"cart_id\":\"cart\",\"buyer_user_id\":\""+buyer+"\",\"items\":[{\"item_id\":\"i\",\"product_id\":\"p\",\"sku_id\":\"sku\",\"shop_id\":\"s\",\"quantity\":2,\"item_revision\":7,\"unit_price_snapshot\":99}]}");
        assertEquals("CHECKOUT_PRODUCT_UNAVAILABLE",assertThrows(CheckoutException.class,
                ()->client.read(buyer,"i,missing","r",null)).code());
        assertThrows(IllegalArgumentException.class,()->client.read(buyer,"i,","r",null));
    }

    @Test void sharedTransportClassifiesErrorsAndRejectsInvalidEnvelopes() {
        UpstreamHttp http=new UpstreamHttp(base(),"secret");
        response="{\"error\":{\"code\":\"ORDER_IDEMPOTENCY_CONFLICT\"}}"; status=409;
        var conflict=assertThrows(UpstreamHttp.UpstreamFailure.class,()->http.get("/resource","r",null));
        assertEquals(409,conflict.status()); assertEquals("ORDER_IDEMPOTENCY_CONFLICT",conflict.code());
        status=404;
        assertEquals(404,assertThrows(UpstreamHttp.UpstreamFailure.class,()->http.get("/resource","r",null)).status());
        for (int error : List.of(401,503)) {
            status=error;
            assertEquals("CHECKOUT_DEPENDENCY_UNAVAILABLE",assertThrows(CheckoutException.class,
                    ()->http.get("/resource","r",null)).code());
        }
        status=200; response="{\"unexpected\":true}";
        assertThrows(CheckoutException.class,()->http.get("/resource","r",null));
        assertThrows(CheckoutException.class,()->new UpstreamHttp(base(),"").get("/resource","r",null));
    }
}
