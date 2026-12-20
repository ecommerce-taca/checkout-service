package com.taca.checkout.integration;

import com.taca.checkout.platform.CheckoutException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

@Component
public class AuthUserClient {
    private final UpstreamHttp http;
    public AuthUserClient(@Value("${checkout.upstream.auth.url:http://localhost:8081}") String url,
                          @Value("${checkout.upstream.auth.token:}") String token) { http=new UpstreamHttp(url,token); }
    public BuyerAddress buyerAddress(UUID buyerId,UUID addressId,String requestId,String traceparent) {
        Map<String,Object> data;
        try { data=http.get("/api/v1/internal/checkout-buyers/"+buyerId+"/addresses/"+addressId,requestId,traceparent); }
        catch (UpstreamHttp.UpstreamFailure e) {
            if (e.status()==404) throw new CheckoutException("CHECKOUT_ADDRESS_INVALID",HttpStatus.BAD_REQUEST,"Buyer address unavailable");
            throw unavailable();
        }
        if (!buyerId.toString().equals(data.get("buyer_user_id")) || !addressId.toString().equals(data.get("address_id"))
                || !(data.get("buyer_email") instanceof String email) || email.isBlank()
                || !(data.get("address_snapshot") instanceof Map<?,?> raw)) throw unavailable();
        Map<String,Object> address=new LinkedHashMap<>();
        for (String key:java.util.List.of("recipient_name","phone","line1","line2","country_code","province_code","province","ward_code","ward","district","postal_code"))
            address.put(key,raw.get(key));
        for (String key:java.util.List.of("recipient_name","phone","line1","province","ward"))
            if (!(address.get(key) instanceof String s) || s.isBlank()) throw unavailable();
        return new BuyerAddress(buyerId,addressId,email,java.util.Collections.unmodifiableMap(address));
    }
    public Pickup pickup(UUID shopId,String requestId,String traceparent) {
        Map<String,Object> data;
        try { data=http.get("/api/v1/internal/shops/"+shopId+"/pickup-address",requestId,traceparent); }
        catch (UpstreamHttp.UpstreamFailure e) {
            if (e.status()==409) throw new CheckoutException("CHECKOUT_SHOP_WAREHOUSE_MISSING",HttpStatus.CONFLICT,"Shop warehouse missing");
            throw unavailable();
        }
        if (!shopId.toString().equals(data.get("shop_id")) || !(data.get("address") instanceof Map<?,?> raw)
                || !(data.get("contact_name") instanceof String name) || !(data.get("contact_phone") instanceof String phone)
                || !(data.get("cod_enabled") instanceof Boolean cod)) throw unavailable();
        Map<String,Object> address=new LinkedHashMap<>();
        for (String key:java.util.List.of("line1","line2","ward","district","province","postal_code")) address.put(key,raw.get(key));
        address.put("contact_name",name); address.put("phone",phone);
        return new Pickup(shopId,cod,address);
    }
    private static CheckoutException unavailable() { return new CheckoutException("CHECKOUT_DEPENDENCY_UNAVAILABLE",HttpStatus.SERVICE_UNAVAILABLE,"Auth unavailable"); }
    public record BuyerAddress(UUID buyerId,UUID addressId,String email,Map<String,Object> addressSnapshot) {}
    public record Pickup(UUID shopId,boolean codEnabled,Map<String,Object> addressSnapshot) {}
}
