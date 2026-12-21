package com.taca.checkout.integration;

import com.taca.checkout.platform.CheckoutException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

@Component
public class CartClient {
    private final UpstreamHttp http;
    public CartClient(@Value("${checkout.upstream.cart.url:http://localhost:8082}") String url,
                      @Value("${checkout.upstream.cart.token:}") String token) { http=new UpstreamHttp(url,token); }
    public Cart read(UUID buyer,String selectedItemIds,String requestId,String traceparent) {
        List<String> selected=selectedItemIds==null?null:java.util.Arrays.stream(selectedItemIds.split(",",-1)).map(String::trim).toList();
        if (selected!=null && (selected.isEmpty() || selected.size()>100 || selected.stream().distinct().count()!=selected.size()
                || selected.stream().anyMatch(id->!id.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}"))))
            throw new IllegalArgumentException("Invalid selected items");
        String path="/api/v1/internal/carts/"+buyer+(selectedItemIds==null?"":"?item_ids="+URLEncoder.encode(selectedItemIds,StandardCharsets.UTF_8));
        Map<String,Object> data;
        try { data=http.get(path,requestId,traceparent); }
        catch (UpstreamHttp.UpstreamFailure e) { throw unavailable(); }
        if (!buyer.toString().equals(data.get("buyer_user_id")) || !(data.get("items") instanceof List<?> rows)) throw unavailable();
        Object cartId=data.get("cart_id");
        if (cartId==null && !rows.isEmpty()) throw unavailable();
        List<Item> items=new ArrayList<>();
        for (Object value:rows) {
            if (!(value instanceof Map<?,?> row)) throw unavailable();
            String id=required(row,"item_id"),product=required(row,"product_id"),sku=required(row,"sku_id"),shop=required(row,"shop_id");
            long quantity=number(row.get("quantity")),revision=number(row.get("item_revision")),price=number(row.get("unit_price_snapshot"));
            if (quantity<1||revision<1||price<1) throw unavailable();
            items.add(new Item(id,product,sku,shop,Math.toIntExact(quantity),revision,price));
        }
        if (selected!=null && items.isEmpty())
            throw new CheckoutException("CHECKOUT_CART_EMPTY",HttpStatus.CONFLICT,"Cart selection is empty");
        if (selected!=null && !new java.util.HashSet<>(items.stream().map(Item::itemId).toList()).equals(new java.util.HashSet<>(selected)))
            throw new CheckoutException("CHECKOUT_PRODUCT_UNAVAILABLE",HttpStatus.CONFLICT,"Selected cart item unavailable");
        return new Cart(cartId==null?null:cartId.toString(),List.copyOf(items));
    }
    public Map<String,Object> checkedOut(UUID buyer,Cart cart,String groupId,String requestId,String traceparent) {
        if (cart.cartId()==null||cart.items().isEmpty()) throw new IllegalArgumentException("No selected items");
        Map<String,Long> revisions=new LinkedHashMap<>();
        for (Item item:cart.items()) {
            if (revisions.putIfAbsent(item.itemId(),item.itemRevision())!=null) throw new IllegalArgumentException("Duplicate item ID");
        }
        return checkedOut(buyer,cart.cartId(),groupId,revisions,requestId,traceparent);
    }
    public Map<String,Object> checkedOut(UUID buyer,String cartId,String groupId,Map<String,Long> revisions,
                                         String requestId,String traceparent) {
        if (cartId==null || revisions.isEmpty()) throw new IllegalArgumentException("No selected items");
        return http.post("/api/v1/internal/carts/"+buyer+"/checked-out",Map.of(
                "cart_id",cartId,"checkout_group_id",groupId,"item_ids",new ArrayList<>(revisions.keySet()),
                "expected_item_revisions",revisions),null,requestId,traceparent);
    }
    private static String required(Map<?,?> data,String key) {
        if (!(data.get(key) instanceof String value)||value.isBlank()) throw unavailable(); return value;
    }
    private static long number(Object value) {
        if (!(value instanceof Number number)) throw unavailable();
        try { return new java.math.BigDecimal(number.toString()).longValueExact(); }
        catch (ArithmeticException e) { throw unavailable(); }
    }
    private static CheckoutException unavailable() { return new CheckoutException("CHECKOUT_DEPENDENCY_UNAVAILABLE",HttpStatus.SERVICE_UNAVAILABLE,"Cart unavailable"); }
    public record Item(String itemId,String productId,String skuId,String shopId,int quantity,long itemRevision,long unitPriceSnapshot) {}
    public record Cart(String cartId,List<Item> items) {}
}
