package com.taca.checkout.voucher;

import com.taca.checkout.platform.ActorContext;
import com.taca.checkout.platform.CheckoutException;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/vouchers")
public class BuyerVoucherController {
    private final BuyerVoucherService service;
    public BuyerVoucherController(BuyerVoucherService service) { this.service=service; }
    @GetMapping
    public Map<String,Object> list(@RequestParam(required=false) String scope,@RequestParam(name="shop_id",required=false) String shopId,
            @RequestParam(name="product_id",required=false) String productId,@RequestParam(name="cart_id",required=false) String cartId,
            @RequestParam(name="item_ids",required=false) String itemIds,@RequestParam(required=false) String status,
            @RequestParam(defaultValue="1") int page,@RequestParam(defaultValue="20") int size,HttpServletRequest request) {
        if (productId!=null) throw new CheckoutException("CHECKOUT_DEPENDENCY_UNAVAILABLE",HttpStatus.SERVICE_UNAVAILABLE,"Product lookup required");
        UUID buyer=actorOptional(request);
        if (cartId!=null && buyer==null) throw new CheckoutException("CHECKOUT_UNAUTHENTICATED",HttpStatus.UNAUTHORIZED,"Buyer required");
        BuyerVoucherService.Page result=service.list(buyer,cartId,itemIds,scope,shopId,status,page,size,request.getHeader("X-Request-ID"));
        return page(result,page,size,request);
    }
    @GetMapping("/validate")
    public Map<String,Object> validate(@RequestParam String code,@RequestParam(name="cart_id") String cartId,
            @RequestParam(name="shop_id",required=false) String shopId,@RequestParam(name="item_ids",required=false) String itemIds,
            HttpServletRequest request) {
        return envelope(service.validate(ActorContext.from(request).userId(),code,cartId,shopId,itemIds,request.getHeader("X-Request-ID")),request);
    }
    @GetMapping("/redemptions")
    public Map<String,Object> history(@RequestParam(defaultValue="1") int page,@RequestParam(defaultValue="20") int size,
            @RequestParam(required=false) Instant from,@RequestParam(required=false) Instant to,HttpServletRequest request) {
        return page(service.history(ActorContext.from(request).userId(),page,size,from,to),page,size,request);
    }
    private static UUID actorOptional(HttpServletRequest request) {
        Object value=request.getAttribute(ActorContext.ATTRIBUTE);
        return value instanceof ActorContext actor?actor.userId():null;
    }
    private static Map<String,Object> page(BuyerVoucherService.Page result,int page,int size,HttpServletRequest request) {
        Map<String,Object> response=envelope(result.data(),request);
        @SuppressWarnings("unchecked") Map<String,Object> meta=(Map<String,Object>)response.get("meta");
        meta.put("page",page); meta.put("size",size); meta.put("total",result.total());
        meta.put("total_pages",(result.total()+size-1)/size);
        if (result.totalSaved()!=null) { meta.put("total_saved",result.totalSaved()); meta.put("currency","VND"); }
        return response;
    }
    private static Map<String,Object> envelope(Object data,HttpServletRequest request) {
        Map<String,Object> meta=new LinkedHashMap<>(); meta.put("request_id",request.getAttribute("checkout.request_id"));
        Map<String,Object> response=new LinkedHashMap<>(); response.put("data",data); response.put("meta",meta); return response;
    }
}
