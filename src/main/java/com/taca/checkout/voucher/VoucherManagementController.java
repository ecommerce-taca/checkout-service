package com.taca.checkout.voucher;

import com.taca.checkout.platform.ActorContext;
import com.taca.checkout.platform.CheckoutException;
import jakarta.servlet.http.HttpServletRequest;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1")
public class VoucherManagementController {
    private final VoucherManagementService service;
    public VoucherManagementController(VoucherManagementService service) { this.service=service; }

    @PostMapping("/seller/vouchers")
    public ResponseEntity<Map<String,Object>> sellerCreate(@RequestBody Map<String,Object> body,HttpServletRequest request) {
        ActorContext actor=seller(request);
        return ResponseEntity.status(HttpStatus.CREATED).body(envelope(service.create(body,actor.userId(),shop(actor),false),request));
    }
    @GetMapping("/seller/vouchers")
    public Map<String,Object> sellerList(@RequestParam(required=false) String status,@RequestParam(required=false) String code,
            @RequestParam(defaultValue="1") int page,@RequestParam(defaultValue="20") int size,HttpServletRequest request) {
        return pagedEnvelope(service.listManagedPage(shop(seller(request)),false,status,code,null,page,size),page,size,request);
    }
    @PutMapping("/seller/vouchers/{id}")
    public Map<String,Object> sellerUpdate(@PathVariable UUID id,@RequestBody Map<String,Object> body,HttpServletRequest request) {
        return envelope(service.update(id,body,shop(seller(request)),false),request);
    }
    @DeleteMapping("/seller/vouchers/{id}")
    public Map<String,Object> sellerDelete(@PathVariable UUID id,@RequestBody Map<String,Object> body,HttpServletRequest request) {
        return envelope(service.inactivate(id,version(body),shop(seller(request)),false),request);
    }
    @PostMapping("/admin/vouchers")
    public ResponseEntity<Map<String,Object>> adminCreate(@RequestBody Map<String,Object> body,HttpServletRequest request) {
        ActorContext actor=admin(request,true);
        return ResponseEntity.status(HttpStatus.CREATED).body(envelope(service.create(body,actor.userId(),null,true),request));
    }
    @GetMapping("/admin/vouchers")
    public Map<String,Object> adminList(@RequestParam(required=false) String status,@RequestParam(required=false) String code,
            @RequestParam(required=false) String scope,@RequestParam(defaultValue="1") int page,
            @RequestParam(defaultValue="20") int size,HttpServletRequest request) {
        admin(request,false);
        return pagedEnvelope(service.listManagedPage(null,true,status,code,scope,page,size),page,size,request);
    }
    @PutMapping("/admin/vouchers/{id}")
    public Map<String,Object> adminUpdate(@PathVariable UUID id,@RequestBody Map<String,Object> body,HttpServletRequest request) {
        admin(request,true);
        return envelope(service.update(id,body,null,true),request);
    }
    @DeleteMapping("/admin/vouchers/{id}")
    public Map<String,Object> adminDelete(@PathVariable UUID id,@RequestBody Map<String,Object> body,HttpServletRequest request) {
        admin(request,true);
        return envelope(service.inactivate(id,version(body),null,true),request);
    }

    private static ActorContext seller(HttpServletRequest request) {
        ActorContext actor=ActorContext.from(request);
        if (!has(actor.roles(),"SELLER") || actor.shopScope()==null || actor.shopScope().isBlank()) throw forbidden();
        return actor;
    }
    private static UUID shop(ActorContext actor) {
        try { return UUID.fromString(actor.shopScope()); }
        catch (IllegalArgumentException e) { throw forbidden(); }
    }
    private static ActorContext admin(HttpServletRequest request,boolean mutation) {
        ActorContext actor=ActorContext.from(request);
        if (!has(actor.roles(),"ADMIN") || !has(actor.permissions(),"VOUCHER_MANAGE")) throw forbidden();
        if (mutation && !"true".equals(request.getHeader("X-MFA-Step-Up"))) throw forbidden();
        return actor;
    }
    private static boolean has(String values,String expected) {
        return values!=null && java.util.Arrays.stream(values.split("[,\\s]+"))
                .map(String::trim).anyMatch(expected::equals);
    }
    private static long version(Map<String,Object> body) {
        if (body==null || !(body.get("version") instanceof Number number)) throw new CheckoutException("CHECKOUT_INVALID_INPUT",HttpStatus.BAD_REQUEST,"Missing version");
        try { return new java.math.BigDecimal(number.toString()).longValueExact(); }
        catch (ArithmeticException e) { throw new CheckoutException("CHECKOUT_INVALID_INPUT",HttpStatus.BAD_REQUEST,"Invalid version"); }
    }
    private static CheckoutException forbidden() { return new CheckoutException("CHECKOUT_FORBIDDEN",HttpStatus.FORBIDDEN,"Forbidden"); }
    private static Map<String,Object> pagedEnvelope(VoucherManagementService.ManagedPage result,int page,int size,HttpServletRequest request) {
        Map<String,Object> response=envelope(result.data(),request);
        @SuppressWarnings("unchecked") Map<String,Object> meta=(Map<String,Object>)response.get("meta");
        meta.put("page",page); meta.put("size",size); meta.put("total",result.total());
        meta.put("total_pages",result.total()==0?1:(result.total()+size-1)/size);
        if (result.extraMeta()!=null) meta.putAll(result.extraMeta());
        return response;
    }
    private static Map<String,Object> envelope(Object data,HttpServletRequest request) {
        Map<String,Object> meta=new LinkedHashMap<>(); meta.put("request_id",request.getAttribute("checkout.request_id"));
        Map<String,Object> response=new LinkedHashMap<>(); response.put("data",data); response.put("meta",meta); return response;
    }
}
