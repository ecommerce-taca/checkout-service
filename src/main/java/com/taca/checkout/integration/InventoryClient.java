package com.taca.checkout.integration;

import com.taca.checkout.platform.CheckoutException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

@Component
public class InventoryClient {
    private static final Logger log=LoggerFactory.getLogger(InventoryClient.class);
    private final UpstreamHttp http;
    public InventoryClient(@Value("${checkout.upstream.inventory.url:http://localhost:8082}") String url,
                           @Value("${checkout.upstream.inventory.token:}") String token) { http=new UpstreamHttp(url,token); }
    public List<Availability> availability(List<String> skuIds,String requestId,String traceparent) {
        if (skuIds==null || skuIds.isEmpty() || skuIds.stream().anyMatch(id->id==null||id.isBlank())) throw new IllegalArgumentException("Invalid SKU list");
        List<String> ids=skuIds.stream().distinct().toList();
        Map<String,Availability> found=new LinkedHashMap<>();
        for (int offset=0;offset<ids.size();offset+=100) {
            List<String> batch=ids.subList(offset,Math.min(ids.size(),offset+100));
            fetch(batch,found,requestId,traceparent);
        }
        if (found.size()!=ids.size() || !found.keySet().containsAll(ids)) throw unavailable();
        return ids.stream().map(found::get).toList();
    }
    private void fetch(List<String> batch,Map<String,Availability> found,String requestId,String traceparent) {
        String query=URLEncoder.encode(String.join(",",batch),StandardCharsets.UTF_8);
        List<?> rows;
        try { rows=http.getList("/internal/inventory/availability?sku_ids="+query,requestId,traceparent); }
        catch (UpstreamHttp.UpstreamFailure e) {
            if (e.status()!=404 || !e.code().equals("INVENTORY_SKU_NOT_FOUND")) {
                log.warn("Inventory availability rejected: status={}, code={}, request_id={}",e.status(),e.code(),safeRequestId(requestId));
                throw unavailable();
            }
            if (batch.size()==1) { found.put(batch.getFirst(),new Availability(batch.getFirst(),0,"MISSING")); return; }
            int middle=batch.size()/2;
            fetch(batch.subList(0,middle),found,requestId,traceparent);
            fetch(batch.subList(middle,batch.size()),found,requestId,traceparent);
            return;
        }
        for (Object row:rows) {
            if (!(row instanceof Map<?,?> data) || !(data.get("sku_id") instanceof String id) || !batch.contains(id)
                    || !(data.get("available_qty") instanceof Number qty) || !(data.get("status") instanceof String status)) throw unavailable();
            long quantity;
            try { quantity=new java.math.BigDecimal(qty.toString()).longValueExact(); }
            catch (ArithmeticException e) { throw unavailable(); }
            Availability value=new Availability(id,quantity,status);
            if (value.availableQty()<0 || found.putIfAbsent(id,value)!=null) throw unavailable();
        }
    }
    public Map<String,Object> reserve(String intentId,Instant expiresAt,List<Map<String,Object>> items,String key,String requestId,String traceparent) {
        if (items==null||items.isEmpty()||items.size()>100||key==null||key.isBlank()) throw new IllegalArgumentException("Invalid reservation");
        Map<String,Object> data;
        try {
            data=http.post("/internal/inventory/reservations",
                    Map.of("order_intent_id",intentId,"expires_at",expiresAt.toString(),"items",items),key,requestId,traceparent);
        } catch (UpstreamHttp.UpstreamFailure e) {
            if (e.code().equals("INVENTORY_STOCK_INSUFFICIENT") || e.code().equals("INVENTORY_SKU_DISABLED") || e.code().equals("INVENTORY_SKU_NOT_FOUND"))
                throw new CheckoutException("CHECKOUT_STOCK_UNAVAILABLE",HttpStatus.CONFLICT,"Stock unavailable");
            if (e.code().equals("INVENTORY_IDEMPOTENCY_CONFLICT"))
                throw new CheckoutException("CHECKOUT_IDEMPOTENCY_CONFLICT",HttpStatus.CONFLICT,"Reservation key conflict");
            throw unavailable();
        }
        if (!"RESERVED".equals(data.get("status")) || data.get("reservation_id")==null) throw unavailable();
        return data;
    }
    public Map<String,Object> release(String reservationId,String reason,String requestId,String traceparent) {
        try {
            var result=http.post("/internal/inventory/reservations/"+reservationId+"/release",Map.of("reason",reason),"release-"+reservationId,requestId,traceparent);
            if (!reservationId.equals(result.get("reservation_id")) || !List.of("RELEASED","EXPIRED").contains(result.get("status"))) throw unavailable();
            return result;
        }
        catch (UpstreamHttp.UpstreamFailure e) { throw unavailable(); }
    }
    private static CheckoutException unavailable() { return new CheckoutException("CHECKOUT_DEPENDENCY_UNAVAILABLE",HttpStatus.SERVICE_UNAVAILABLE,"Inventory unavailable"); }
    public record Availability(String skuId,long availableQty,String status) {}
    private static String safeRequestId(String value) {
        return value!=null && value.matches("[A-Za-z0-9._:-]{1,64}")?value:"unknown";
    }
}
