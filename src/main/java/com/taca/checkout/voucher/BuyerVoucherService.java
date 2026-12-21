package com.taca.checkout.voucher;

import com.taca.checkout.platform.CheckoutException;
import com.taca.checkout.platform.UuidBinary;
import com.taca.checkout.voucher.VoucherCartClient.Cart;
import java.math.BigInteger;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

@Service
public class BuyerVoucherService {
    private final JdbcTemplate jdbc;
    private final VoucherCartClient cartClient;
    public BuyerVoucherService(JdbcTemplate jdbc,VoucherCartClient cartClient) { this.jdbc=jdbc; this.cartClient=cartClient; }

    public Page list(UUID buyer,String cartId,String itemIds,String scope,String shopId,String status,int page,int size,String requestId) {
        checkPage(page,size);
        if (itemIds!=null && cartId==null) throw invalid();
        Cart cart=cartId==null?null:cart(buyer,cartId,itemIds,requestId);
        String mode=status==null?"AVAILABLE":status;
        if (!List.of("AVAILABLE","EXPIRING_SOON","EXPIRED").contains(mode)) throw invalid();
        if (scope!=null && !List.of("PLATFORM","SHOP","FREESHIP").contains(scope)) throw invalid();
        Instant now=Instant.now();
        List<Map<String,Object>> all=jdbc.query("SELECT * FROM vouchers WHERE status IN ('ACTIVE','EXPIRED') ORDER BY starts_at DESC,id",
                (rs,n)->VoucherManagementService.row(rs));
        List<Map<String,Object>> matches=new ArrayList<>();
        for (Map<String,Object> source:all) {
            String state=(String)source.get("status"); Instant expiry=Instant.parse((String)source.get("expires_at"));
            Instant start=Instant.parse((String)source.get("starts_at"));
            boolean expired=expiry.isBefore(now)||!expiry.isAfter(now)||state.equals("EXPIRED");
            if (mode.equals("EXPIRED") ? !expired || expiry.isBefore(now.minus(30,ChronoUnit.DAYS))
                    : !state.equals("ACTIVE") || expired || start.isAfter(now) || mode.equals("EXPIRING_SOON") && expiry.isAfter(now.plus(7,ChronoUnit.DAYS))) continue;
            if (scope!=null && !scope.equals(source.get("scope"))) continue;
            if (shopId!=null && source.get("shop_id")!=null && !shopId.equals(source.get("shop_id"))) continue;
            if (shopId!=null && source.get("shop_id")==null && scope!=null && scope.equals("SHOP")) continue;
            Map<String,Object> row=new LinkedHashMap<>(source);
            Eligibility eligibility=mode.equals("EXPIRED")?new Eligibility(false,"EXPIRED",0L)
                    :cart==null?new Eligibility(null,null,null):eligibility(source,cart,buyer);
            row.put("eligible",eligibility.eligible); row.put("ineligible_reason",eligibility.reason);
            row.put("discount_amount",eligibility.discount);
            matches.add(row);
        }
        int from=Math.min(matches.size(),Math.multiplyExact(page-1,size));
        return new Page(matches.subList(from,Math.min(matches.size(),from+size)),matches.size());
    }

    public Map<String,Object> validate(UUID buyer,String code,String cartId,String shopId,String itemIds,String requestId) {
        if (buyer==null || cartId==null || code==null || code.isBlank() || code.trim().length()>32) throw invalid();
        Cart cart=cart(buyer,cartId,itemIds,requestId);
        String normalized=code.trim().toUpperCase(java.util.Locale.ROOT);
        List<Map<String,Object>> all=jdbc.query("SELECT * FROM vouchers WHERE code=? AND status IN ('ACTIVE','EXPIRED')",
                (rs,n)->VoucherManagementService.row(rs),normalized);
        List<Map<String,Object>> candidates=new ArrayList<>();
        for (Map<String,Object> voucher:all) {
            if (shopId!=null && voucher.get("shop_id")!=null && !shopId.equals(voucher.get("shop_id"))) continue;
            if (voucher.get("scope").equals("SHOP") && cart.items().stream().noneMatch(item->item.shopId().equals(voucher.get("shop_id")))) continue;
            candidates.add(voucher);
        }
        if (candidates.isEmpty()) return Map.of("valid",false,"reason","NOT_FOUND");
        if (candidates.size()>1) {
            List<Map<String,Object>> choices=new ArrayList<>();
            for (Map<String,Object> candidate:candidates) {
                Map<String,Object> choice=new LinkedHashMap<>();
                for (String key:List.of("voucher_id","scope","shop_id","title")) choice.put(key,candidate.get(key));
                choices.add(choice);
            }
            return Map.of("valid",false,"reason","AMBIGUOUS_CODE","candidates",choices);
        }
        Map<String,Object> voucher=candidates.getFirst();
        Eligibility result=eligibility(voucher,cart,buyer);
        if (!Boolean.TRUE.equals(result.eligible)) return Map.of("valid",false,"reason",result.reason);
        Map<String,Object> response=new LinkedHashMap<>();
        for (String key:List.of("voucher_id","code","scope","shop_id","discount_type","value","min_order","expires_at")) response.put(key,voucher.get(key));
        response.put("valid",true); response.put("discount_amount",result.discount);
        response.put("applicable_item_ids",cart.items().stream().filter(item->!voucher.get("scope").equals("SHOP") || item.shopId().equals(voucher.get("shop_id"))).map(VoucherCartClient.CartItem::itemId).toList());
        response.put("warnings",List.of()); return response;
    }

    public Page history(UUID buyer,int page,int size,Instant from,Instant to) {
        checkPage(page,size);
        if (buyer==null || from!=null && to!=null && from.isAfter(to)) throw invalid();
        List<Map<String,Object>> rows=jdbc.query("SELECT r.code_snapshot,r.scope,v.shop_id,r.order_id,r.discount_amount,r.redeemed_at FROM voucher_redemptions r JOIN vouchers v ON v.id=r.voucher_id WHERE r.user_id=? AND r.status='REDEEMED' AND (? IS NULL OR r.redeemed_at>=?) AND (? IS NULL OR r.redeemed_at<=?) ORDER BY r.redeemed_at DESC,r.id",
                (rs,n)->{
                    Map<String,Object> row=new LinkedHashMap<>(); row.put("code",rs.getString(1)); row.put("scope",rs.getString(2));
                    byte[] shop=rs.getBytes(3),order=rs.getBytes(4);
                    row.put("shop_id",shop==null?null:UuidBinary.decode(shop).toString());
                    row.put("order_id",order==null?null:UuidBinary.decode(order).toString());
                    row.put("discount_amount",rs.getLong(5)); row.put("redeemed_at",rs.getTimestamp(6).toInstant().toString()); return row;
                },UuidBinary.encode(buyer),from==null?null:java.sql.Timestamp.from(from),from==null?null:java.sql.Timestamp.from(from),
                to==null?null:java.sql.Timestamp.from(to),to==null?null:java.sql.Timestamp.from(to));
        long saved=0; for (Map<String,Object> row:rows) saved=Math.addExact(saved,(Long)row.get("discount_amount"));
        int offset=Math.min(rows.size(),Math.multiplyExact(page-1,size));
        return new Page(rows.subList(offset,Math.min(rows.size(),offset+size)),rows.size(),saved);
    }

    private Eligibility eligibility(Map<String,Object> voucher,Cart cart,UUID buyer) {
        Instant now=Instant.now();
        if (!voucher.get("status").equals("ACTIVE") || !Instant.parse((String)voucher.get("expires_at")).isAfter(now)) return new Eligibility(false,"EXPIRED",0L);
        if (Instant.parse((String)voucher.get("starts_at")).isAfter(now)) return new Eligibility(false,"NOT_STARTED",0L);
        Integer limit=(Integer)voucher.get("usage_limit");
        if (limit!=null && (Integer)voucher.get("used_count")>=limit) return new Eligibility(false,"USAGE_LIMIT_REACHED",0L);
        if (buyer!=null) {
            Integer used=jdbc.queryForObject("SELECT COUNT(*) FROM voucher_redemptions WHERE voucher_id=? AND user_id=? AND status IN ('HELD','REDEEMED')",
                    Integer.class,UuidBinary.encode(UUID.fromString((String)voucher.get("voucher_id"))),UuidBinary.encode(buyer));
            if (used!=null && used>0) return new Eligibility(false,"ALREADY_USED",0L);
        }
        long base=0;
        for (var item:cart.items()) if (!voucher.get("scope").equals("SHOP") || item.shopId().equals(voucher.get("shop_id"))) base=Math.addExact(base,item.lineTotal());
        if (base==0) return new Eligibility(false,"SCOPE_MISMATCH",0L);
        if (base<(Long)voucher.get("min_order")) return new Eligibility(false,"MIN_ORDER_NOT_MET",0L);
        if (voucher.get("scope").equals("FREESHIP")) throw new CheckoutException("CHECKOUT_DEPENDENCY_UNAVAILABLE",HttpStatus.SERVICE_UNAVAILABLE,"Shipment quote required");
        long discount=voucher.get("discount_type").equals("PERCENT")?
                BigInteger.valueOf(base).multiply(BigInteger.valueOf((Long)voucher.get("value"))).divide(BigInteger.valueOf(100)).longValueExact():
                Math.min(base,(Long)voucher.get("value"));
        Object max=voucher.get("max_discount_amount"); if (max!=null) discount=Math.min(discount,((Number)max).longValue());
        if (voucher.get("scope").equals("SHOP")) discount=Math.min(discount,base-1);
        return new Eligibility(true,null,discount);
    }
    private Cart cart(UUID buyer,String cartId,String itemIds,String requestId) {
        if (buyer==null || cartId==null) throw invalid();
        return cartClient.read(buyer,cartId,itemIds,requestId);
    }
    private static void checkPage(int page,int size) { if (page<1||size<1||size>100) throw invalid(); }
    private static CheckoutException invalid() { return new CheckoutException("CHECKOUT_INVALID_INPUT",HttpStatus.BAD_REQUEST,"Invalid voucher query"); }
    private record Eligibility(Boolean eligible,String reason,Long discount) {}
    public record Page(List<Map<String,Object>> data,int total,Long totalSaved) {
        Page(List<Map<String,Object>> data,int total) { this(data,total,null); }
    }
}
