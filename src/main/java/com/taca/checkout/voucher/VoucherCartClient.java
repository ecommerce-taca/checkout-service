package com.taca.checkout.voucher;

import com.taca.checkout.platform.CheckoutException;
import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

@Component
public class VoucherCartClient {
    private final RestClient http;
    private final String baseUrl,token;
    public VoucherCartClient(@Value("${checkout.cart.base-url:http://localhost:8082}") String baseUrl,
                             @Value("${checkout.cart.internal-token:}") String token) {
        SimpleClientHttpRequestFactory factory=new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofSeconds(2)); factory.setReadTimeout(Duration.ofSeconds(3));
        this.http=RestClient.builder().requestFactory(factory).build();
        this.baseUrl=baseUrl.replaceAll("/+$",""); this.token=token;
    }
    public Cart read(UUID buyer,String cartId,String itemIds,String requestId) {
        if (token.isBlank()) throw unavailable();
        try {
            String suffix=itemIds==null?"":"?item_ids="+java.net.URLEncoder.encode(itemIds,java.nio.charset.StandardCharsets.UTF_8);
            Map<?,?> envelope=http.get().uri(URI.create(baseUrl+"/api/v1/internal/carts/"+buyer+suffix))
                    .header("X-Internal-Service-Token",token).header("X-Request-ID",requestId==null?"":requestId)
                    .retrieve().body(Map.class);
            if (envelope==null || !(envelope.get("data") instanceof Map<?,?> data)) throw unavailable();
            Object actual=data.get("cart_id");
            if (actual==null || !actual.toString().equals(cartId) || !buyer.toString().equals(String.valueOf(data.get("buyer_user_id"))))
                throw new CheckoutException("CHECKOUT_INVALID_INPUT",HttpStatus.BAD_REQUEST,"Cart does not belong to buyer");
            if (!(data.get("items") instanceof List<?> items)) throw unavailable();
            List<CartItem> parsed=new ArrayList<>();
            for (Object value:items) {
                if (!(value instanceof Map<?,?> item)) throw unavailable();
                String id=String.valueOf(item.get("item_id")),shop=String.valueOf(item.get("shop_id"));
                long price=number(item.get("unit_price_snapshot")),quantity=number(item.get("quantity"));
                if (price<=0 || quantity<=0 || quantity>999) throw unavailable();
                parsed.add(new CartItem(id,shop,Math.multiplyExact(price,quantity)));
            }
            return new Cart(parsed);
        } catch (CheckoutException e) { throw e; }
        catch (RuntimeException e) { throw unavailable(); }
    }
    private static long number(Object value) { return new java.math.BigDecimal(value.toString()).longValueExact(); }
    private static CheckoutException unavailable() { return new CheckoutException("CHECKOUT_DEPENDENCY_UNAVAILABLE",HttpStatus.SERVICE_UNAVAILABLE,"Cart unavailable"); }
    public record CartItem(String itemId,String shopId,long lineTotal) {}
    public record Cart(List<CartItem> items) {}
}
