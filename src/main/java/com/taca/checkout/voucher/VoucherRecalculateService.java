package com.taca.checkout.voucher;

import com.taca.checkout.platform.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;
import static com.taca.checkout.platform.UuidBinary.encode;
import static com.taca.checkout.platform.UuidBinary.decode;
import static com.taca.checkout.voucher.VoucherRecalculateController.invalid;

@Service
public class VoucherRecalculateService {
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final VoucherRedemptionService redemptions;
    private final ObjectMapper json=new ObjectMapper();
    public VoucherRecalculateService(JdbcTemplate db,TransactionTemplate tx,VoucherRedemptionService redemptions) {
        this.db=db; this.tx=tx; this.redemptions=redemptions;
    }
    record Order(UUID id,long subtotal,long shop,long platform,long shipping,long free,long tax,long total,long absorbed,boolean cancelled) {}
    record Allocation(UUID voucher,UUID order,String scope,String code,long min,long amount) {}

    public Map<String,Object> recalculate(UUID group,String key,VoucherRecalculateController.Body body) {
        if(body.cancelled()==null || body.cancelled().isEmpty() || body.remaining()==null) throw invalid();
        Set<UUID> cancelled=new HashSet<>(body.cancelled());
        Map<UUID,Boolean> remaining=new HashMap<>();
        if(cancelled.contains(null) || cancelled.size()!=body.cancelled().size()) throw invalid();
        for(var r:body.remaining()) {
            if(r==null || r.id()==null || r.captured()==null || cancelled.contains(r.id())
                    || remaining.putIfAbsent(r.id(),r.captured())!=null) throw invalid();
        }
        String hash=hash(json.writeValueAsString(List.of(cancelled.stream().map(UUID::toString).sorted().toList(),
                remaining.entrySet().stream().sorted(Map.Entry.comparingByKey()).map(e->List.of(e.getKey().toString(),e.getValue())).toList())));
        return tx.execute(s->{
            byte[] gid=encode(group);
            var states=db.queryForList("SELECT status FROM checkout_groups WHERE id=? FOR UPDATE",String.class,gid);
            if(states.isEmpty()) throw new CheckoutException("CHECKOUT_GROUP_NOT_FOUND",HttpStatus.NOT_FOUND,"Checkout group not found");
            if(!states.getFirst().equals("ORDERS_CREATED")) throw invalid();
            var prior=db.query("SELECT request_hash,response_snapshot FROM idempotency_keys WHERE `key`=? AND user_id=? AND operation='RECALCULATE'",
                    (r,n)->Map.entry(r.getString(1),r.getString(2)),key,gid);
            if(!prior.isEmpty()) {
                if(!prior.getFirst().getKey().equals(hash)) throw new CheckoutException("CHECKOUT_IDEMPOTENCY_CONFLICT",HttpStatus.CONFLICT,"Key conflict");
                @SuppressWarnings("unchecked") Map<String,Object> response=json.readValue(prior.getFirst().getValue(),Map.class);
                return response;
            }
            List<Order> orders=db.query("SELECT order_id,subtotal,shop_discount,platform_discount,shipping_fee,freeship_discount,tax,grand_total,absorbed_amount,status FROM checkout_group_orders WHERE checkout_group_id=? ORDER BY order_id",
                    (r,n)->new Order(decode(r.getBytes(1)),r.getLong(2),r.getLong(3),r.getLong(4),r.getLong(5),r.getLong(6),r.getLong(7),r.getLong(8),r.getLong(9),r.getString(10).equals("CANCELLED")),gid);
            Set<UUID> all=new HashSet<>(); orders.forEach(o->all.add(o.id()));
            Set<UUID> supplied=new HashSet<>(cancelled); supplied.addAll(remaining.keySet());
            if(!all.equals(supplied)) throw invalid();
            Set<UUID> before=new HashSet<>(), active=new HashSet<>();
            for(var o:orders) if(!o.cancelled()) { before.add(o.id()); if(!cancelled.contains(o.id())) active.add(o.id()); }
            List<Allocation> allocations=db.query("SELECT voucher_id,order_id,scope,code_snapshot,min_order,discount_amount FROM checkout_voucher_allocations WHERE checkout_group_id=? ORDER BY voucher_id,order_id",
                    (r,n)->new Allocation(decode(r.getBytes(1)),decode(r.getBytes(2)),r.getString(3),r.getString(4),r.getLong(5),r.getLong(6)),gid);
            var oldAbs=absorbed(orders,allocations,before);
            var newAbs=absorbed(orders,allocations,active);
            for(UUID id:before) if(!active.contains(id))
                db.update("UPDATE checkout_group_orders SET status='CANCELLED',absorbed_amount=0,updated_at=NOW(6) WHERE checkout_group_id=? AND order_id=?",gid,encode(id));
            List<Map<String,Object>> released=new ArrayList<>(),updates=new ArrayList<>(),resultOrders=new ArrayList<>();
            var byVoucher=new LinkedHashMap<UUID,List<Allocation>>();
            for(var a:allocations) byVoucher.computeIfAbsent(a.voucher(),ignored->new ArrayList<>()).add(a);
            for(var entry:byVoucher.entrySet()) {
                UUID voucher=entry.getKey(); var shares=entry.getValue(); var first=shares.getFirst();
                long previous=sum(shares,before), next=sum(shares,active);
                if(previous!=next) {
                    updates.add(map("voucher_id",voucher,"code",first.code(),"discount_amount_before",previous,"discount_amount_after",next));
                    if(next==0) {
                        redemptions.release(group,List.of(voucher));
                        released.add(map("voucher_id",voucher,"code",first.code(),"scope",first.scope()));
                        releaseEvent(group,voucher,first,orders,shares,active);
                    } else {
                        db.update("UPDATE voucher_redemptions SET discount_amount=? WHERE checkout_group_id=? AND voucher_id=?",next,gid,encode(voucher));
                    }
                }
                for(var a:shares) {
                    long was=oldAbs.getOrDefault(a,0L), now=newAbs.getOrDefault(a,0L);
                    if(was!=now || before.contains(a.order()) && !active.contains(a.order())) {
                        String type=!active.contains(a.order())?"SHARE_RELEASED":"VOUCHER_ADJUSTMENT_ABSORBED";
                        String adjustmentKey=hash(group+":"+key+":"+voucher+":"+a.order());
                        long total=orders.stream().filter(o->o.id().equals(a.order())).findFirst().orElseThrow().total();
                        db.update("INSERT INTO voucher_adjustments (id,checkout_group_id,order_id,voucher_id,adjustment_key,type,grand_total_before,grand_total_after,absorbed_amount,idempotency_key,created_at) VALUES (?,?,?,?,?,?,?,?,?,?,NOW(6))",
                                encode(UuidV7.generate()),gid,encode(a.order()),encode(voucher),adjustmentKey,type,total,total,now,key);
                    }
                }
            }
            for(var o:orders) if(active.contains(o.id())) {
                long absorbed=0;
                List<Map<String,Object>> applied=new ArrayList<>();
                for(var a:allocations) if(a.order().equals(o.id())) {
                    absorbed=Math.addExact(absorbed,newAbs.getOrDefault(a,0L));
                    applied.add(map("voucher_id",a.voucher(),"scope",a.scope(),"code",a.code(),"discount_amount",a.amount()));
                }
                db.update("UPDATE checkout_group_orders SET absorbed_amount=?,updated_at=NOW(6) WHERE checkout_group_id=? AND order_id=?",absorbed,gid,encode(o.id()));
                var items=db.query("SELECT order_item_id,discount_allocated,tax_amount FROM checkout_group_items WHERE checkout_group_id=? AND order_id=? ORDER BY order_item_id",
                        (r,n)->map("order_item_id",decode(r.getBytes(1)),"discount_allocated",r.getLong(2),"tax_amount",r.getLong(3)),gid,encode(o.id()));
                var amounts=map("subtotal",o.subtotal(),"shop_discount",o.shop(),"platform_discount",o.platform(),
                        "shipping_fee",o.shipping(),"freeship_discount",o.free(),"discount",Math.addExact(o.shop(),o.platform()),
                        "tax",o.tax(),"grand_total",o.total());
                resultOrders.add(map("order_id",o.id(),"amounts",amounts,"items",items,"applied_vouchers",applied,
                        "absorbed_amount",absorbed,"adjustment",absorbed>0?"VOUCHER_ADJUSTMENT_ABSORBED":"NONE"));
            }
            var result=map("checkout_group_id",group,"orders",resultOrders,"released_vouchers",released,"redemption_updates",updates);
            db.update("INSERT INTO voucher_recalculation_audit (id,checkout_group_id,idempotency_key,request_snapshot,created_at) VALUES (?,?,?,?,NOW(6))",
                    encode(UuidV7.generate()),gid,key,json.writeValueAsString(body));
            db.update("INSERT INTO idempotency_keys (`key`,user_id,operation,request_hash,response_snapshot,status,expires_at) VALUES (?,?,'RECALCULATE',?,?,'COMPLETED',DATE_ADD(NOW(6),INTERVAL 24 HOUR))",
                    key,gid,hash,json.writeValueAsString(result));
            return result;
        });
    }
    private Map<Allocation,Long> absorbed(List<Order> orders,List<Allocation> allocations,Set<UUID> active) {
        long subtotal=0,goods=0;
        for(var o:orders) if(active.contains(o.id())) {
            subtotal=Math.addExact(subtotal,o.subtotal());
            goods=Math.addExact(goods,o.subtotal()-o.shop());
        }
        Map<Allocation,Long> result=new HashMap<>();
        for(var a:allocations) if(active.contains(a.order()) && !a.scope().equals("SHOP")
                && (a.scope().equals("FREESHIP")?subtotal:goods)<a.min()) result.put(a,a.amount());
        return result;
    }
    private void releaseEvent(UUID group,UUID voucher,Allocation first,List<Order> orders,List<Allocation> shares,Set<UUID> active) {
        UUID buyer=db.queryForObject("SELECT buyer_user_id FROM checkout_groups WHERE id=?",(r,n)->decode(r.getBytes(1)),encode(group));
        var payload=map("voucher_id",voucher,"code",first.code(),"scope",first.scope(),"checkout_group_id",group,
                "order_id",first.scope().equals("SHOP")?first.order():null,"buyer",Map.of("user_id",buyer),
                "reason",active.isEmpty()?"GROUP_CANCELLED":"SHARE_RELEASED","released_at",java.time.Instant.now().toString());
        db.update("INSERT INTO outbox_events (event_id,aggregate_type,aggregate_id,event_type,schema_version,payload,occurred_at) VALUES (?,'VOUCHER',?,'voucher.released',1,?,NOW(6))",
                encode(UuidV7.generate()),encode(voucher),json.writeValueAsString(payload));
    }
    private static long sum(List<Allocation> shares,Set<UUID> ids) {
        long n=0; for(var a:shares) if(ids.contains(a.order())) n=Math.addExact(n,a.amount()); return n;
    }
    private static Map<String,Object> map(Object... args) {
        Map<String,Object> m=new LinkedHashMap<>(); for(int i=0;i<args.length;i+=2) m.put((String)args[i],args[i+1]); return m;
    }
    private static String hash(String s) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8))); }
        catch(Exception e) { throw new IllegalStateException(e); }
    }
}
