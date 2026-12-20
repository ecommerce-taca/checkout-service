package com.taca.checkout.preview;

import static org.junit.jupiter.api.Assertions.*;

import com.taca.checkout.platform.UuidV7;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.DriverManager;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import tools.jackson.databind.ObjectMapper;

/** Opt-in against a disposable two-shop environment with a platform voucher. */
@EnabledIfEnvironmentVariable(named="CHECKOUT_PREVIEW_LIVE_TEST",matches="true")
class PreviewLiveIT {
    private final ObjectMapper json=new ObjectMapper();
    private final HttpClient http=HttpClient.newHttpClient();

    @Test void twoShopsVoucherShippingAndOwnership() throws Exception {
        String buyer=env("BUYER"),address=env("ADDRESS"),shop=env("SHOP"),product=env("PRODUCT"),sku=env("SKU");
        String voucher=env("VOUCHER");
        String before=dbState(voucher);
        var body=Map.of("cart_id",env("CART"),"selected_item_ids",List.of(env("ITEM_A"),env("ITEM_B")),
                "address_id",address,"voucher_ids",List.of(voucher));
        var response=send("POST","/api/v1/checkout/preview",buyer,json.writeValueAsString(body));
        assertEquals(200,response.statusCode());
        var data=json.readTree(response.body()).path("data");
        assertEquals(2,data.path("shops").size());
        assertEquals(520000,data.path("summary").path("grand_total").asLong());
        assertEquals(40000,data.path("summary").path("shipping_fee").asLong());
        assertEquals(100000,data.path("summary").path("discount").asLong());
        assertEquals(43636,data.path("summary").path("tax").asLong());
        assertFalse(data.path("quote_token").asString().isBlank());
        String shipping="/api/v1/checkout/shipping-fee?from_shop_id="+shop+"&to_address_id="+address+"&items="+product+":"+sku+":2";
        assertEquals(200,send("GET",shipping,buyer,null).statusCode());
        assertEquals(400,send("GET",shipping,UuidV7.generate().toString(),null).statusCode());
        assertEquals(before,dbState(voucher));
    }

    private String dbState(String voucher) throws Exception {
        try (var connection=DriverManager.getConnection(required("CHECKOUT_DB_URL"),required("CHECKOUT_DB_USER"),required("CHECKOUT_DB_PASSWORD"));
             var statement=connection.prepareStatement("SELECT (SELECT COUNT(*) FROM checkout_groups), (SELECT COUNT(*) FROM voucher_redemptions), used_count FROM vouchers WHERE id=UNHEX(REPLACE(?,'-',''))")) {
            statement.setString(1,voucher);
            try (var rows=statement.executeQuery()) {
                assertTrue(rows.next());
                return rows.getLong(1)+":"+rows.getLong(2)+":"+rows.getLong(3);
            }
        }
    }
    private HttpResponse<String> send(String method,String path,String buyer,String body) throws Exception {
        var builder=HttpRequest.newBuilder(URI.create(required("CHECKOUT_PREVIEW_LIVE_URL")+path))
                .header("X-Gateway-Service-Token",required("CHECKOUT_GATEWAY_TOKEN")).header("X-User-ID",buyer);
        if (body==null) builder.GET();
        else builder.header("Content-Type","application/json").POST(HttpRequest.BodyPublishers.ofString(body));
        return http.send(builder.build(),HttpResponse.BodyHandlers.ofString());
    }
    private static String env(String name) { return required("CHECKOUT_PREVIEW_LIVE_"+name); }
    private static String required(String name) {
        String value=System.getenv(name);
        if (value==null || value.isBlank()) throw new IllegalStateException(name+" required");
        return value;
    }
}
