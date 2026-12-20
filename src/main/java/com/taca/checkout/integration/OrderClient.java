package com.taca.checkout.integration;

import com.taca.checkout.platform.CheckoutException;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

@Component
public class OrderClient {
    private final UpstreamHttp http;
    public OrderClient(@Value("${checkout.upstream.order.url:http://localhost:8085}") String url,
                       @Value("${checkout.upstream.order.token:}") String token) { http=new UpstreamHttp(url,token); }
    public Map<String,Object> create(String groupId,Map<String,Object> immutableBody,String requestId,String traceparent) {
        if (!groupId.equals(immutableBody.get("checkout_group_id"))) throw new IllegalArgumentException("Group/body mismatch");
        return http.post("/internal/orders",immutableBody,groupId,requestId,traceparent);
    }
    public Map<String,Object> lookup(String groupId,String requestId,String traceparent) {
        Map<String,Object> data=http.get("/internal/orders?checkout_group_id="+groupId,requestId,traceparent);
        if (!groupId.equals(data.get("checkout_group_id")) || !(data.get("orders") instanceof java.util.List<?>)) throw unavailable();
        return data;
    }
    public Map<String,Object> abort(String groupId,String requestId,String traceparent) {
        Map<String,Object> data=http.post("/internal/orders/checkout-groups/"+groupId+"/abort",null,null,requestId,traceparent);
        if (!groupId.equals(data.get("checkout_group_id")) || !java.util.List.of("ABORTED","CREATED").contains(data.get("status"))) throw unavailable();
        return data;
    }
    private static CheckoutException unavailable() { return new CheckoutException("CHECKOUT_DEPENDENCY_UNAVAILABLE",HttpStatus.SERVICE_UNAVAILABLE,"Order unavailable"); }
}
