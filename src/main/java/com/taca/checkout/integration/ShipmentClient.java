package com.taca.checkout.integration;

import com.taca.checkout.platform.CheckoutException;
import java.util.List;
import java.util.Map;
import java.time.Instant;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

@Component
public class ShipmentClient {
    private final UpstreamHttp http;
    private final String carrier,environment;
    public ShipmentClient(@Value("${checkout.upstream.shipment.url:http://localhost:8084}") String url,
                          @Value("${checkout.upstream.shipment.token:}") String token,
                          @Value("${checkout.upstream.shipment.carrier:GHN}") String carrier,
                          @Value("${checkout.environment:local}") String environment) {
        http=new UpstreamHttp(url,token); this.carrier=carrier; this.environment=environment;
    }
    public String carrier() { return carrier; }
    public long quote(String shopId,Map<String,Object> from,Map<String,Object> to,List<Map<String,Object>> items,String requestId,String traceparent) {
        return quoteDetails(shopId,from,to,items,requestId,traceparent).fee();
    }
    public Quote quoteDetails(String shopId,Map<String,Object> from,Map<String,Object> to,List<Map<String,Object>> items,String requestId,String traceparent) {
        if ("MOCK".equals(carrier) && !List.of("local","test","staging").contains(environment)) throw unavailable();
        if (from==null||to==null||items==null||items.isEmpty()||items.size()>100) throw new IllegalArgumentException("Invalid quote");
        for (Map<String,Object> item:items)
            if (item.get("sku_id")==null||item.get("product_id")==null||item.get("title")==null||item.get("quantity")==null)
                throw new IllegalArgumentException("Incomplete shipping item");
        Map<String,Object> data;
        try {
            data=http.post("/api/v1/internal/shipping/quote",Map.of(
                    "from_shop_id",shopId,"from_address_snapshot",from,"to_address_snapshot",to,"items",items,"carrier",carrier),
                    null,requestId,traceparent);
        } catch (UpstreamHttp.UpstreamFailure e) { throw unavailable(); }
        if (!(data.get("fee") instanceof Number number)||!"VND".equals(data.get("currency"))) throw unavailable();
        try {
            long fee=new java.math.BigDecimal(number.toString()).longValueExact();
            if (fee<0) throw unavailable();
            Instant expires=Instant.parse((String)data.get("quote_expires_at"));
            if (!expires.isAfter(Instant.now())) throw unavailable();
            Integer min=null,max=null;
            if (data.get("estimate") instanceof Map<?,?> estimate) {
                if (!(estimate.get("min_days") instanceof Number a) || !(estimate.get("max_days") instanceof Number b)) throw unavailable();
                min=a.intValue(); max=b.intValue();
                if (min<0 || max<min) throw unavailable();
            }
            return new Quote(fee,min,max,expires);
        } catch (RuntimeException e) { throw unavailable(); }
    }
    public record Quote(long fee,Integer minDays,Integer maxDays,Instant expiresAt) {}
    private static CheckoutException unavailable() { return new CheckoutException("CHECKOUT_DEPENDENCY_UNAVAILABLE",HttpStatus.SERVICE_UNAVAILABLE,"Shipping quote unavailable"); }
}
