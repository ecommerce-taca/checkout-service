package com.taca.checkout.saga;

import com.taca.checkout.integration.CartClient;
import com.taca.checkout.integration.InventoryClient;
import com.taca.checkout.integration.OrderClient;
import com.taca.checkout.integration.UpstreamHttp;
import com.taca.checkout.platform.CheckoutException;
import com.taca.checkout.platform.UuidV7;
import com.taca.checkout.preview.CheckoutPreviewService;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.*;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

@Service
public class CheckoutPlaceService {
    private final CheckoutPreviewService preview;
    private final CheckoutSagaStore store;
    private final InventoryClient inventory;
    private final OrderClient orders;
    private final CartClient carts;
    private final ObjectMapper json=new ObjectMapper();
    public CheckoutPlaceService(CheckoutPreviewService preview,CheckoutSagaStore store,InventoryClient inventory,OrderClient orders,CartClient carts) {
        this.preview=preview; this.store=store; this.inventory=inventory; this.orders=orders; this.carts=carts;
    }

    public Map<String,Object> place(UUID buyer,String key,CheckoutPreviewService.Request input,
            String method,String token,String request,String trace) {
        if (key==null || !key.matches("[A-Za-z0-9._:-]{1,128}") || input==null
                || !("COD".equals(method)||"VNPAY".equals(method)) || token==null || token.isBlank()
                || token.length()>8192 || input.selectedItemIds()==null
                || input.selectedItemIds().stream().anyMatch(Objects::isNull)
                || input.voucherIds()!=null && input.voucherIds().stream().anyMatch(Objects::isNull)) throw invalid();
        String hash=hash(json.writeValueAsString(CheckoutPlan.map("cart_id",input.cartId(),
                "selected_item_ids",input.selectedItemIds().stream().sorted().toList(),
                "address_id",input.addressId(),"voucher_ids",input.voucherIds()==null?List.of():input.voucherIds().stream().sorted().toList(),
                "payment_method",method,"quote_token",token)));
        var existing=store.find(buyer,key);
        if (existing.isPresent()) return replay(existing.get(),hash);
        var prepared=preview.verifyForPlace(buyer,input,token,request,trace);
        if ("COD".equals(method)) {
            @SuppressWarnings("unchecked") var shops=(List<Map<String,Object>>)prepared.snapshot().get("shops");
            if (shops.stream().anyMatch(s->!Boolean.TRUE.equals(s.get("cod_enabled"))))
                throw error("CHECKOUT_COD_UNAVAILABLE",HttpStatus.CONFLICT,"COD unavailable");
        }
        var plan=CheckoutPlan.from(buyer,method,prepared);
        UUID group=UuidV7.generate();
        Instant deadline=Instant.now().plusSeconds(900);
        try { store.begin(group,buyer,key,hash,input.cartId(),method,deadline,plan,prepared.snapshot()); }
        catch (DuplicateKeyException e) {
            var raced=store.find(buyer,key);
            if (raced.isPresent()) return replay(raced.get(),hash);
            throw e;
        }
        Map<String,String> reservations=new LinkedHashMap<>();
        try {
            for (var child:plan.children()) {
                store.extendRequestLease(group);
                String step="reserve-"+child.orderId();
                var result=inventory.reserve(child.orderId().toString(),deadline,child.inventoryItems(),step,request,trace);
                String reservation=UUID.fromString((String)result.get("reservation_id")).toString();
                reservations.put(child.orderId().toString(),reservation);
                store.step(group,step,result);
            }
        } catch (CheckoutException e) {
            if ("CHECKOUT_STOCK_UNAVAILABLE".equals(e.code())) {
                try {
                    for (String reservation:reservations.values()) {
                        store.releaseIntent(group,reservation);
                        var released=inventory.release(reservation,"CHECKOUT_FAILED",request,trace);
                        store.step(group,"release-"+reservation,released);
                    }
                    store.failed(group,new ArrayList<>(plan.discounts().keySet()),e.code());
                } catch (RuntimeException releaseFailure) { store.uncertain(group); throw progress(); }
                throw e;
            }
            store.uncertain(group); throw progress();
        } catch (RuntimeException e) { store.uncertain(group); throw progress(); }
        try {
            store.extendRequestLease(group);
            List<Map<String,Object>> children=new ArrayList<>();
            for (var child:plan.children()) {
                var order=new LinkedHashMap<>(child.order());
                order.put("reservation_id",reservations.get(child.orderId().toString()));
                children.add(order);
            }
            var body=new LinkedHashMap<>(plan.root());
            body.put("checkout_group_id",group.toString());
            body.put("reservation_expires_at",deadline.toString());
            body.put("orders",children);
            store.orderIntent(group,body);
            var result=orders.create(group.toString(),body,request,trace);
            validateOrderResult(group,plan,reservations,result,method,deadline);
            store.complete(group,buyer,plan,prepared.snapshot(),reservations,result);
            // The durable cleanup job remains pending if Cart or the delivery marker is unavailable.
            try {
                Map<String,Long> revisions=new LinkedHashMap<>();
                @SuppressWarnings("unchecked") var items=(List<Map<String,Object>>)prepared.snapshot().get("items");
                for (var item:items) revisions.put((String)item.get("item_id"),CheckoutPlan.num(item,"revision"));
                carts.checkedOut(buyer,input.cartId(),group.toString(),revisions,request,trace);
                store.cleanupDelivered(group);
            } catch (RuntimeException cleanupFailure) { /* Recovery processes the pending job. */ }
            return result;
        } catch (UpstreamHttp.UpstreamFailure e) {
            if (e.status()==400 || e.status()==404 || e.status()==409) {
                try {
                    var fence=orders.abort(group.toString(),request,trace);
                    if (!"ABORTED".equals(fence.get("status"))) { store.uncertain(group); throw progress(); }
                    for (String reservation:reservations.values()) {
                        store.releaseIntent(group,reservation);
                        var released=inventory.release(reservation,"CHECKOUT_FAILED",request,trace);
                        store.step(group,"release-"+reservation,released);
                    }
                    store.failed(group,new ArrayList<>(plan.discounts().keySet()),"CHECKOUT_DEPENDENCY_UNAVAILABLE");
                } catch (RuntimeException uncertain) { store.uncertain(group); throw progress(); }
                throw error("CHECKOUT_DEPENDENCY_UNAVAILABLE",HttpStatus.SERVICE_UNAVAILABLE,"Order rejected checkout");
            }
            store.uncertain(group);
            throw progress();
        } catch (RuntimeException e) {
            // An absent response or local commit failure cannot establish that Order did not create orders.
            store.uncertain(group);
            throw progress();
        }
    }
    @SuppressWarnings("unchecked")
    public static void validateOrderResult(UUID group,CheckoutPlan plan,Map<String,String> reservations,
                                    Map<String,Object> data,String method,Instant deadline) {
        if (!group.toString().equals(data.get("checkout_group_id")) || !(data.get("orders") instanceof List<?> rows)
                || rows.size()!=plan.children().size() || !(data.get("payment_next_action") instanceof Map<?,?> action)
                || !(data.get("reservation_expires_at") instanceof String expiry)) throw progress();
        try { if (!Instant.parse(expiry).equals(deadline)) throw progress(); }
        catch (RuntimeException e) { throw progress(); }
        Map<String,CheckoutPlan.Child> expected=new HashMap<>();
        for (var child:plan.children()) expected.put(child.orderId().toString(),child);
        for (Object row:rows) {
            if (!(row instanceof Map<?,?> order)) throw progress();
            var child=expected.remove(order.get("order_id"));
            if (child==null || !child.shopId().equals(order.get("shop_id"))
                    || !reservations.get(child.orderId().toString()).equals(order.get("reservation_id"))
                    || !(order.get("order_number") instanceof String)
                    || !(order.get("status") instanceof String) || !(order.get("payment_status") instanceof String)) throw progress();
            if ("COD".equals(method) && (!"PENDING_INVENTORY".equals(order.get("status"))
                    || !"PENDING_COD".equals(order.get("payment_status")))
                    || "VNPAY".equals(method) && (!"PENDING_PAYMENT".equals(order.get("status"))
                    || !"PENDING".equals(order.get("payment_status")))) throw progress();
        }
        if (!expected.isEmpty() || ("COD".equals(method) && !"NONE".equals(action.get("type")))
                || ("VNPAY".equals(method) && !List.of("VNPAY_QR","RETRY_LATER").contains(action.get("type")))) throw progress();
    }
    @SuppressWarnings("unchecked")
    private Map<String,Object> replay(CheckoutSagaStore.Existing existing,String hash) {
        if (!existing.hash().equals(hash)) throw error("CHECKOUT_IDEMPOTENCY_CONFLICT",HttpStatus.CONFLICT,"Idempotency key conflict");
        if ("ORDERS_CREATED".equals(existing.status()) && existing.response()!=null)
            return json.readValue(existing.response(),Map.class);
        if ("FAILED".equals(existing.status()) && "CHECKOUT_STOCK_UNAVAILABLE".equals(existing.failure()))
            throw error(existing.failure(),HttpStatus.CONFLICT,"Stock unavailable");
        if ("FAILED".equals(existing.status()) && "CHECKOUT_DEPENDENCY_UNAVAILABLE".equals(existing.failure()))
            throw error(existing.failure(),HttpStatus.SERVICE_UNAVAILABLE,"Order rejected checkout");
        if ("FAILED".equals(existing.status()) && "CHECKOUT_RESERVATION_EXPIRED".equals(existing.failure()))
            throw error(existing.failure(),HttpStatus.CONFLICT,"Reservation expired");
        throw progress();
    }
    private static String hash(String value) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8))); }
        catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }
    static CheckoutException invalid() { return error("CHECKOUT_INVALID_INPUT",HttpStatus.BAD_REQUEST,"Invalid checkout input"); }
    static CheckoutException progress() { return error("CHECKOUT_IN_PROGRESS",HttpStatus.CONFLICT,"Checkout is being reconciled"); }
    private static CheckoutException error(String code,HttpStatus status,String message) { return new CheckoutException(code,status,message); }
}
