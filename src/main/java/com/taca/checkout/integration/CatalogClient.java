package com.taca.checkout.integration;

import com.taca.checkout.platform.CheckoutException;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

@Component
public class CatalogClient {
    private final UpstreamHttp http;
    public CatalogClient(@Value("${checkout.upstream.catalog.url:http://localhost:3000}") String url,
                         @Value("${checkout.upstream.catalog.token:}") String token) { http=new UpstreamHttp(url,token,true); }
    public Product product(String productId,String skuId,String expectedShop,String requestId,String traceparent) {
        Map<String,Object> data;
        try { data=http.get("/api/v1/products/"+productId,requestId,traceparent); }
        catch (UpstreamHttp.UpstreamFailure e) {
            if (e.status()==404) throw new CheckoutException("CHECKOUT_PRODUCT_UNAVAILABLE",HttpStatus.CONFLICT,"Product unavailable");
            throw unavailable();
        }
        if (!productId.equals(data.get("product_id")) || !"ACTIVE".equals(data.get("status"))
                || !(data.get("shop") instanceof Map<?,?> shop) || !expectedShop.equals(shop.get("shop_id")))
            throw new CheckoutException("CHECKOUT_PRODUCT_UNAVAILABLE",HttpStatus.CONFLICT,"Product unavailable");
        if (!(shop.get("name") instanceof String name) || name.isBlank() || !(data.get("title") instanceof String title) || title.isBlank()) throw unavailable();
        Integer tax=integer(data.get("tax_rate_bps"));
        if (tax==null || tax<0 || tax>10000) throw unavailable();
        if (!(data.get("skus") instanceof List<?> skus)) throw unavailable();
        for (Object candidate:skus) {
            if (!(candidate instanceof Map<?,?> sku) || !skuId.equals(sku.get("sku_id"))) continue;
            if (!(sku.get("price") instanceof Map<?,?> price) || !"VND".equals(price.get("currency"))) throw unavailable();
            Long amount=longValue(price.get("sale_price"));
            if (amount==null) throw unavailable();
            if (amount<=0) throw new CheckoutException("CHECKOUT_PRODUCT_UNAVAILABLE",HttpStatus.CONFLICT,"SKU price unavailable");
            String sellerSku=sku.get("seller_sku") instanceof String value?value:null;
            return new Product(productId,skuId,expectedShop,name,title,sellerSku,amount,tax,
                    variantLabel(data.get("attributes"),sku.get("attributes")));
        }
        throw new CheckoutException("CHECKOUT_PRODUCT_UNAVAILABLE",HttpStatus.CONFLICT,"SKU unavailable");
    }
    private static Long longValue(Object value) {
        if (!(value instanceof Number number)) return null;
        try { return new java.math.BigDecimal(number.toString()).longValueExact(); }
        catch (ArithmeticException e) { return null; }
    }
    private static Integer integer(Object value) {
        Long number=longValue(value); return number==null||number>Integer.MAX_VALUE||number<Integer.MIN_VALUE?null:number.intValue();
    }
    private static CheckoutException unavailable() { return new CheckoutException("CHECKOUT_DEPENDENCY_UNAVAILABLE",HttpStatus.SERVICE_UNAVAILABLE,"Catalog unavailable"); }
    private static String variantLabel(Object definitions,Object values) {
        if (!(values instanceof Map<?,?> attributes) || attributes.isEmpty()) return "";
        Map<String,String> labels=new java.util.HashMap<>();
        if (definitions instanceof List<?> list) for (Object definition:list)
            if (definition instanceof Map<?,?> field && field.get("key") instanceof String key && field.get("label") instanceof String label)
                labels.put(key,label);
        return attributes.entrySet().stream().sorted(java.util.Comparator.comparing(entry->String.valueOf(entry.getKey())))
                .map(entry->labels.getOrDefault(String.valueOf(entry.getKey()),String.valueOf(entry.getKey()))+": "+entry.getValue())
                .collect(java.util.stream.Collectors.joining(", "));
    }
    public record Product(String productId,String skuId,String shopId,String shopName,String title,String sellerSku,long unitPrice,int taxRateBps,String variantLabel) {}
}
