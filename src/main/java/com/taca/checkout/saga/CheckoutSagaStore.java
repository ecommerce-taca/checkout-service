package com.taca.checkout.saga;

import com.taca.checkout.platform.UuidBinary;
import com.taca.checkout.platform.UuidV7;
import com.taca.checkout.voucher.VoucherRedemptionService;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

@Repository
public class CheckoutSagaStore {
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final VoucherRedemptionService vouchers;
    private final ObjectMapper json=new ObjectMapper();

    public CheckoutSagaStore(JdbcTemplate db,TransactionTemplate tx,VoucherRedemptionService vouchers) {
        this.db=db; this.tx=tx; this.vouchers=vouchers;
    }
    public record Existing(UUID id,String hash,String status,String failure,String response) {}
    public Optional<Existing> find(UUID buyer,String key) {
        return db.query("SELECT id,request_hash,status,failure_reason,response_snapshot FROM checkout_groups WHERE buyer_user_id=? AND idempotency_key=?",
                (r,n)->new Existing(UuidBinary.decode(r.getBytes(1)),r.getString(2),r.getString(3),r.getString(4),r.getString(5)),
                UuidBinary.encode(buyer),key).stream().findFirst();
    }
    public void begin(UUID group,UUID buyer,String key,String hash,String cart,String method,Instant deadline,CheckoutPlan plan,
                      Map<String,Object> snapshot) {
        tx.executeWithoutResult(s->{
            Instant now=Instant.now();
            var ids=plan.discounts().keySet().stream().map(UUID::toString).sorted().toList();
            db.update("INSERT INTO checkout_groups (id,buyer_user_id,cart_id,idempotency_key,request_hash,payment_method,status,voucher_ids,grand_total,reservation_deadline,created_at,updated_at) VALUES (?,?,?,?,?,?,'PENDING',?,?,?,?,?)",
                    bin(group),bin(buyer),cart,key,hash,method,write(ids),
                    plan.children().stream().mapToLong(c->c.amount().grandTotal()).reduce(0,Math::addExact),
                    Timestamp.from(deadline),Timestamp.from(now),Timestamp.from(now));
            db.update("INSERT INTO idempotency_keys (`key`,user_id,operation,request_hash,status,expires_at) VALUES (?,?,'PLACE_CHECKOUT',?,'PROCESSING',?)",
                    key,bin(buyer),hash,Timestamp.from(now.plusSeconds(86400)));
            vouchers.hold(group,buyer,plan.discounts(),plan.versions());
            db.update("UPDATE checkout_groups SET recovery_until=DATE_ADD(NOW(6),INTERVAL 60 SECOND) WHERE id=?",bin(group));
            var planned=CheckoutPlan.map("plan",plan,"snapshot",snapshot,"buyer",buyer.toString(),
                    "reservation_expires_at",deadline.toString());
            db.update("INSERT INTO checkout_saga_steps (checkout_group_id,step_key,idempotency_key,state,payload,updated_at) VALUES (?,'prepare-order',?,'DONE',?,NOW(6))",
                    bin(group),group.toString(),write(planned));
            for (var child:plan.children()) {
                String step="reserve-"+child.orderId();
                var payload=CheckoutPlan.map("order_id",child.orderId().toString(),"items",child.inventoryItems(),
                        "expires_at",deadline.toString());
                db.update("INSERT INTO checkout_saga_steps (checkout_group_id,step_key,idempotency_key,state,payload,updated_at) VALUES (?,?,?,'PENDING',?,NOW(6))",
                        bin(group),step,step,write(payload));
            }
        });
    }
    public void step(UUID group,String step,Object result) {
        db.update("UPDATE checkout_saga_steps SET state='DONE',result=?,attempt_count=attempt_count+1,updated_at=NOW(6) WHERE checkout_group_id=? AND step_key=?",
                write(result),bin(group),step);
    }
    public void orderIntent(UUID group,Map<String,Object> body) {
        tx.executeWithoutResult(s->{
            db.update("UPDATE checkout_groups SET order_create_request=?,updated_at=NOW(6) WHERE id=?",write(body),bin(group));
            db.update("INSERT INTO checkout_saga_steps (checkout_group_id,step_key,idempotency_key,state,payload,updated_at) VALUES (?,'create-order',?,'PENDING',?,NOW(6))",
                    bin(group),group.toString(),write(body));
        });
    }
    public void releaseIntent(UUID group,String reservation) {
        db.update("INSERT INTO checkout_saga_steps (checkout_group_id,step_key,idempotency_key,state,payload,updated_at) VALUES (?,?,?,'PENDING',?,NOW(6)) ON DUPLICATE KEY UPDATE step_key=step_key",
                bin(group),"release-"+reservation,"release-"+reservation,
                write(CheckoutPlan.map("reservation_id",reservation,"reason","CHECKOUT_FAILED")));
    }
    public void extendRequestLease(UUID group) {
        if (db.update("UPDATE checkout_groups SET recovery_until=DATE_ADD(NOW(6),INTERVAL 60 SECOND) WHERE id=? AND recovery_owner IS NULL AND status='PENDING'",bin(group))!=1)
            throw CheckoutPlaceService.progress();
    }
    public void uncertain(UUID group) {
        db.update("UPDATE checkout_groups SET status='RECONCILING',updated_at=NOW(6) WHERE id=? AND status='PENDING'",bin(group));
    }
    public void cleanupDelivered(UUID group) {
        db.update("UPDATE outbox_events SET published_at=NOW(6) WHERE aggregate_type='CHECKOUT' AND aggregate_id=? AND event_type='cart.cleanup' AND published_at IS NULL",bin(group));
    }
    public void failed(UUID group,List<UUID> voucherIds,String code) {
        tx.executeWithoutResult(s->{
            String state=db.queryForObject("SELECT status FROM checkout_groups WHERE id=? FOR UPDATE",String.class,bin(group));
            if ("FAILED".equals(state)) return;
            if ("ORDERS_CREATED".equals(state)) throw new IllegalStateException("Orders already created");
            vouchers.release(group,voucherIds);
            voucherEvents(group,false);
            db.update("UPDATE checkout_groups SET status='FAILED',failure_reason=?,updated_at=NOW(6) WHERE id=?",code,bin(group));
            db.update("UPDATE idempotency_keys i JOIN checkout_groups g ON i.user_id=g.buyer_user_id AND i.`key`=g.idempotency_key SET i.status='FAILED' WHERE g.id=? AND i.operation='PLACE_CHECKOUT'",bin(group));
        });
    }
    private void voucherEvents(UUID group,boolean redeemed) {
        String status=redeemed?"REDEEMED":"RELEASED";
        db.query("SELECT r.voucher_id,r.order_id,r.user_id,r.scope,r.code_snapshot,r.discount_amount,v.shop_id FROM voucher_redemptions r JOIN vouchers v ON v.id=r.voucher_id WHERE r.checkout_group_id=? AND r.status=?",
                rs->{
                    UUID voucher=UuidBinary.decode(rs.getBytes(1));
                    byte[] order=rs.getBytes(2), shop=rs.getBytes(7);
                    var payload=CheckoutPlan.map("voucher_id",voucher.toString(),"code",rs.getString(5),"scope",rs.getString(4),
                            "checkout_group_id",group.toString(),"order_id",order==null?null:UuidBinary.decode(order).toString(),
                            "buyer",Map.of("user_id",UuidBinary.decode(rs.getBytes(3)).toString()));
                    if(redeemed) {
                        payload.put("shop_id",shop==null?null:UuidBinary.decode(shop).toString());
                        payload.put("discount_amount",rs.getLong(6)); payload.put("redeemed_at",Instant.now().toString());
                    } else {
                        payload.put("reason","CHECKOUT_FAILED"); payload.put("released_at",Instant.now().toString());
                    }
                    db.update("INSERT INTO outbox_events (event_id,aggregate_type,aggregate_id,event_type,schema_version,payload,occurred_at) VALUES (?,'VOUCHER',?,?,1,?,NOW(6))",
                            bin(UuidV7.generate()),bin(voucher),redeemed?"voucher.redeemed":"voucher.released",write(payload));
                },bin(group),status);
    }
    @SuppressWarnings("unchecked")
    public void complete(UUID group,UUID buyer,CheckoutPlan plan,Map<String,Object> snapshot,
                         Map<String,String> reservations,Map<String,Object> response) {
        tx.executeWithoutResult(s->{
            String state=db.queryForObject("SELECT status FROM checkout_groups WHERE id=? FOR UPDATE",String.class,bin(group));
            if ("ORDERS_CREATED".equals(state)) return;
            if ("FAILED".equals(state)) throw new IllegalStateException("Checkout already failed");
            Map<UUID,UUID> voucherOrders=new HashMap<>();
            Map<String,Map<String,Object>> cartItems=new HashMap<>();
            for (var item:(List<Map<String,Object>>)snapshot.get("items")) cartItems.put((String)item.get("item_id"),item);
            for (var child:plan.children()) {
                var a=child.amount();
                UUID order=child.orderId();
                db.update("INSERT INTO checkout_group_orders (checkout_group_id,order_id,shop_id,reservation_id,subtotal,shop_discount,platform_discount,shipping_fee,freeship_discount,tax,grand_total,updated_at) VALUES (?,?,?,?,?,?,?,?,?,?,?,NOW(6))",
                        bin(group),bin(order),bin(UUID.fromString(child.shopId())),bin(UUID.fromString(reservations.get(order.toString()))),
                        a.subtotal(),a.shopDiscount(),a.platformDiscount(),a.shippingFee(),a.freeshipDiscount(),a.tax(),a.grandTotal());
                for(int n=0;n<a.items().size();n++) {
                    var line=a.items().get(n); var item=cartItems.get(line.itemId());
                    var orderItem=child.items().get(n);
                    db.update("INSERT INTO checkout_group_items (order_item_id,checkout_group_id,order_id,product_id,sku_id,cart_item_id,cart_item_revision,unit_price,quantity,tax_rate_bps,discount_allocated,tax_amount) VALUES (?,?,?,?,?,?,?,?,?,?,?,?)",
                            bin(UUID.fromString((String)orderItem.get("order_item_id"))),bin(group),bin(order),
                            bin(UUID.fromString((String)item.get("product_id"))),bin(UUID.fromString((String)item.get("sku_id"))),
                            line.itemId(),CheckoutPlan.num(item,"revision"),CheckoutPlan.num(item,"price"),
                            CheckoutPlan.num(item,"quantity"),line.taxRateBps(),line.discountAllocated(),line.taxAmount());
                }
                for(var voucher:(List<Map<String,Object>>)child.order().get("applied_vouchers")) {
                    UUID id=UUID.fromString((String)voucher.get("voucher_id"));
                    voucherOrders.put(id,"SHOP".equals(voucher.get("scope"))?order:null);
                    var source=((List<Map<String,Object>>)snapshot.get("vouchers")).stream()
                            .filter(v->id.toString().equals(v.get("id"))).findFirst().orElseThrow();
                    db.update("INSERT INTO checkout_voucher_allocations (checkout_group_id,voucher_id,order_id,scope,code_snapshot,min_order,discount_amount) VALUES (?,?,?,?,?,?,?)",
                            bin(group),bin(id),bin(order),voucher.get("scope"),voucher.get("code"),source.get("min_order"),voucher.get("discount_amount"));
                }
            }
            vouchers.redeem(group,voucherOrders);
            voucherEvents(group,true);
            var items=(List<Map<String,Object>>)snapshot.get("items");
            Map<String,Object> revisions=new LinkedHashMap<>();
            for(var item:items) revisions.put((String)item.get("item_id"),item.get("revision"));
            var cleanup=CheckoutPlan.map("buyer_user_id",buyer.toString(),"cart_id",snapshot.get("cart_id"),
                    "checkout_group_id",group.toString(),"item_ids",new ArrayList<>(revisions.keySet()),"expected_item_revisions",revisions);
            db.update("INSERT INTO outbox_events (event_id,aggregate_type,aggregate_id,event_type,schema_version,payload,occurred_at) VALUES (?,'CHECKOUT',?,'cart.cleanup',1,?,NOW(6))",
                    bin(UuidV7.generate()),bin(group),write(cleanup));
            String body=write(response);
            db.update("UPDATE checkout_groups SET status='ORDERS_CREATED',response_snapshot=?,updated_at=NOW(6) WHERE id=?",body,bin(group));
            db.update("UPDATE idempotency_keys i JOIN checkout_groups g ON i.user_id=g.buyer_user_id AND i.`key`=g.idempotency_key SET i.status='COMPLETED',i.response_snapshot=? WHERE g.id=? AND i.operation='PLACE_CHECKOUT'",body,bin(group));
            db.update("UPDATE checkout_saga_steps SET state='DONE',result=?,updated_at=NOW(6) WHERE checkout_group_id=? AND step_key='create-order'",body,bin(group));
        });
    }
    private static byte[] bin(UUID id) { return UuidBinary.encode(id); }
    private String write(Object value) { return json.writeValueAsString(value); }
}
