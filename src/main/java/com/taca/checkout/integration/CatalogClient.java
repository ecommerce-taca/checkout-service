package com.taca.checkout.integration;

import com.taca.checkout.platform.CheckoutException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Semaphore;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

@Component
public class CatalogClient {
    private final UpstreamHttp http;
    private final Semaphore permits;
    @Autowired
    public CatalogClient(@Value("${checkout.upstream.catalog.url:http://localhost:3000}") String url,
                         @Value("${checkout.upstream.catalog.token:}") String token,
                         @Value("${checkout.upstream.catalog.max-concurrency:16}") int concurrency) {
        if (concurrency < 1 || concurrency > 256) throw new IllegalArgumentException("Invalid Catalog concurrency");
        http=new UpstreamHttp(url,token,true); permits=new Semaphore(concurrency);
    }
    public CatalogClient(String url,String token) { this(url,token,16); }
    public Product product(String productId,String skuId,String expectedShop,String requestId,String traceparent) {
        Map<String,Object> data;
        if (!permits.tryAcquire()) throw unavailable();
        try { data=http.get("/api/v1/products/"+productId,requestId,traceparent); }
        catch (UpstreamHttp.UpstreamFailure e) {
            if (e.status()==404) throw new CheckoutException("CHECKOUT_PRODUCT_UNAVAILABLE",HttpStatus.CONFLICT,"Product unavailable");
            throw unavailable();
        } finally { permits.release(); }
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
            Integer weightGram=optionalInt(sku,"weight_gram",0,1_000_000);
            Integer lengthMm=optionalInt(sku,"length_mm",1,10_000);
            Integer widthMm=optionalInt(sku,"width_mm",1,10_000);
            Integer heightMm=optionalInt(sku,"height_mm",1,10_000);
            int dimCount=(lengthMm!=null?1:0)+(widthMm!=null?1:0)+(heightMm!=null?1:0);
            if (dimCount!=0 && dimCount!=3) throw unavailable();
            return new Product(productId,skuId,expectedShop,name,title,sellerSku,amount,tax,
                    variantLabel(data.get("attributes"),sku.get("attributes")),
                    weightGram,lengthMm,widthMm,heightMm);
        }
        throw new CheckoutException("CHECKOUT_PRODUCT_UNAVAILABLE",HttpStatus.CONFLICT,"SKU unavailable");
    }
    private static Integer optionalInt(Map<?,?> source,String field,int min,int max) {
        if (!source.containsKey(field) || source.get(field)==null) return null;
        Integer value=integer(source.get(field));
        if (value==null || value<min || value>max) throw unavailable();
        return value;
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
    public record Product(String productId,String skuId,String shopId,String shopName,String title,String sellerSku,
                          long unitPrice,int taxRateBps,String variantLabel,
                          Integer weightGram,Integer lengthMm,Integer widthMm,Integer heightMm) {
        public Product(String productId,String skuId,String shopId,String shopName,String title,String sellerSku,
                       long unitPrice,int taxRateBps,String variantLabel) {
            this(productId,skuId,shopId,shopName,title,sellerSku,unitPrice,taxRateBps,variantLabel,null,null,null,null);
        }
    }
}
