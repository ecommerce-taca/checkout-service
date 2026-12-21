package com.taca.checkout.integration;

import static org.junit.jupiter.api.Assertions.*;
import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import tools.jackson.databind.ObjectMapper;

/** Read-only smoke against an isolated Gateway with real Auth-issued JWTs. */
@EnabledIfEnvironmentVariable(named="CHECKOUT_GATEWAY_LIVE_TEST",matches="true")
class GatewayLiveIT {
    private final HttpClient http=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final ObjectMapper json=new ObjectMapper();

    @Test void rolesSpoofingAndInternalRoutes() throws Exception {
        String buyer=required("CHECKOUT_GATEWAY_BUYER_JWT");
        String seller=required("CHECKOUT_GATEWAY_SELLER_JWT");
        String admin=required("CHECKOUT_GATEWAY_ADMIN_JWT");
        String group=required("CHECKOUT_GATEWAY_OTHER_GROUP_ID");
        String status="/api/v1/checkout/"+group+"/status";
        assertEquals(401,send(status,null,Map.of("X-User-ID",required("CHECKOUT_GATEWAY_OTHER_USER_ID"))).statusCode());
        assertEquals(404,send(status,buyer,Map.of("X-User-ID",required("CHECKOUT_GATEWAY_OTHER_USER_ID"))).statusCode());
        assertEquals(403,send("/api/v1/admin/vouchers",buyer,Map.of("X-User-Roles","ADMIN","X-User-Permissions","VOUCHER_MANAGE")).statusCode());
        assertEquals(403,send("/api/v1/seller/vouchers",buyer,Map.of("X-User-Roles","SELLER")).statusCode());
        assertEquals(200,send("/api/v1/seller/vouchers",seller,Map.of()).statusCode());
        assertEquals(200,send("/api/v1/admin/vouchers",admin,Map.of()).statusCode());
        assertEquals(404,send("/api/v1/internal/recovery/groups/"+group+"/replay",admin,Map.of()).statusCode());
        assertEquals(404,send("/internal/checkout-groups/"+group+"/recalculate",admin,Map.of()).statusCode());
    }

    @Test void previewUsesRealGatewayIdentity() throws Exception {
        String body=json.writeValueAsString(Map.of("cart_id",required("CHECKOUT_GATEWAY_CART_ID"),
                "selected_item_ids",List.of(required("CHECKOUT_GATEWAY_ITEM_ID")),
                "address_id",required("CHECKOUT_GATEWAY_ADDRESS_ID"),"voucher_ids",List.of()));
        var request=HttpRequest.newBuilder(URI.create(required("CHECKOUT_GATEWAY_URL")+"/api/v1/checkout/preview"))
                .timeout(Duration.ofSeconds(10)).header("Authorization","Bearer "+required("CHECKOUT_GATEWAY_BUYER_JWT"))
                .header("Content-Type","application/json").POST(HttpRequest.BodyPublishers.ofString(body)).build();
        var response=http.send(request,HttpResponse.BodyHandlers.ofString());
        assertEquals(200,response.statusCode());
        assertFalse(json.readTree(response.body()).path("data").path("quote_token").asString().isBlank());
    }

    private HttpResponse<String> send(String path,String token,Map<String,String> headers) throws Exception {
        var request=HttpRequest.newBuilder(URI.create(required("CHECKOUT_GATEWAY_URL")+path)).timeout(Duration.ofSeconds(10)).GET();
        if (token!=null) request.header("Authorization","Bearer "+token);
        headers.forEach(request::header);
        return http.send(request.build(),HttpResponse.BodyHandlers.ofString());
    }
    private static String required(String name) {
        String value=System.getenv(name);
        if (value==null || value.isBlank()) throw new IllegalStateException(name+" required");
        return value;
    }
}
