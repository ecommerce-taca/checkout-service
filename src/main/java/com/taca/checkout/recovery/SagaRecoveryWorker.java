package com.taca.checkout.recovery;

import com.taca.checkout.integration.*;
import com.taca.checkout.platform.CheckoutException;
import com.taca.checkout.saga.*;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Instant;
import java.util.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

@Component
@ConditionalOnProperty(name="checkout.recovery.enabled",havingValue="true",matchIfMissing=true)
public class SagaRecoveryWorker {
    private final RecoveryStore recovery;
    private final CheckoutSagaStore store;
    private final InventoryClient inventory;
    private final OrderClient orders;
    private final TransactionTemplate tx;
    private final MeterRegistry metrics;
    private final ObjectMapper json=new ObjectMapper();
    public SagaRecoveryWorker(RecoveryStore recovery,CheckoutSagaStore store,InventoryClient inventory,
            OrderClient orders,TransactionTemplate tx,MeterRegistry metrics) {
        this.recovery=recovery; this.store=store; this.inventory=inventory; this.orders=orders; this.tx=tx; this.metrics=metrics;
    }
    @Scheduled(fixedDelayString="${checkout.recovery.poll-ms:5000}")
    public void poll() {
        for(UUID id:recovery.candidates()) {
            String owner=UUID.randomUUID().toString();
            if (!recovery.claim(id,owner)) continue;
            int attempts=0;
            try {
                var group=recovery.load(id,owner); attempts=group.attempts();
                recover(group);
                metrics.counter("checkout.recovery", "result","completed").increment();
            } catch (RuntimeException e) {
                recovery.retry(id,owner,attempts);
                metrics.counter("checkout.recovery","result","retry").increment();
            } finally { recovery.clear(id,owner); }
        }
    }
    @SuppressWarnings("unchecked")
    public void recover(RecoveryStore.Group group) {
        UUID id=group.id(); String owner=group.owner(), request="recovery-"+id;
        var plan=group.context().plan();
        Instant deadline=Instant.parse(group.deadline());
        Map<String,String> reservations=new LinkedHashMap<>();
        for(var child:plan.children()) {
            var step=group.steps().get("reserve-"+child.orderId());
            if(step!=null && step.get("result") instanceof Map<?,?> result && result.get("reservation_id") instanceof String rid)
                reservations.put(child.orderId().toString(),rid);
        }
        if(!Instant.now().isBefore(deadline)) {
            fenceOrFinish(group,reservations,deadline,request,"CHECKOUT_RESERVATION_EXPIRED");
            return;
        }
        if(hasReleaseIntent(group.steps())) {
            String reason=group.orderBody()==null?"CHECKOUT_STOCK_UNAVAILABLE":"CHECKOUT_DEPENDENCY_UNAVAILABLE";
            fenceOrFinish(group,reservations,deadline,request,reason);
            return;
        }
        try {
            if(group.orderBody()==null) {
                for(var child:plan.children()) {
                    if(reservations.containsKey(child.orderId().toString())) continue;
                    recovery.renew(id,owner);
                    String step="reserve-"+child.orderId();
                    var result=inventory.reserve(child.orderId().toString(),deadline,child.inventoryItems(),step,request,null);
                    String rid=UUID.fromString((String)result.get("reservation_id")).toString();
                    store.step(id,step,result); reservations.put(child.orderId().toString(),rid);
                }
                var body=new LinkedHashMap<>(plan.root());
                List<Map<String,Object>> children=new ArrayList<>();
                for(var child:plan.children()) {
                    var row=new LinkedHashMap<>(child.order());
                    row.put("reservation_id",reservations.get(child.orderId().toString())); children.add(row);
                }
                body.put("checkout_group_id",id.toString()); body.put("reservation_expires_at",deadline.toString()); body.put("orders",children);
                recovery.renew(id,owner); store.orderIntent(id,body);
                finish(group,reservations,deadline,body,request);
            } else {
                Map<String,Object> body=json.readValue(group.orderBody(),Map.class);
                finish(group,reservations,deadline,body,request);
            }
        } catch(CheckoutException e) {
            if(!"CHECKOUT_STOCK_UNAVAILABLE".equals(e.code())) throw e;
            fenceOrFinish(group,reservations,deadline,request,e.code());
        } catch(UpstreamHttp.UpstreamFailure e) {
            if(e.status()!=400 && e.status()!=404 && e.status()!=409) throw e;
            fenceOrFinish(group,reservations,deadline,request,"CHECKOUT_DEPENDENCY_UNAVAILABLE");
        }
    }
    private void fenceOrFinish(RecoveryStore.Group group,Map<String,String> reservations,Instant deadline,String request,String reason) {
        recovery.renew(group.id(),group.owner());
        var fence=orders.abort(group.id().toString(),request,null);
        if("CREATED".equals(fence.get("status"))) {
            if(hasReleaseIntent(group.steps()))
                throw new IllegalStateException("Release already initiated for created checkout group "+group.id());
            String stored=recovery.load(group.id(),group.owner()).orderBody();
            if(stored==null) throw new IllegalStateException("Missing order intent");
            @SuppressWarnings("unchecked") Map<String,Object> body=json.readValue(stored,Map.class);
            finish(group,reservations,deadline,body,request); return;
        }
        if(!"ABORTED".equals(fence.get("status"))) throw new IllegalStateException("Unknown fence");
        for(String rid:reservations.values()) {
            var releaseStep=group.steps().get("release-"+rid);
            if(releaseStep!=null && "DONE".equals(releaseStep.get("state"))) continue;
            recovery.renew(group.id(),group.owner());
            store.releaseIntent(group.id(),rid);
            var result=inventory.release(rid,"CHECKOUT_FAILED",request,null);
            store.step(group.id(),"release-"+rid,result);
        }
        tx.executeWithoutResult(s->{
            recovery.assertOwner(group.id(),group.owner());
            store.failed(group.id(),new ArrayList<>(group.context().plan().discounts().keySet()),reason);
        });
    }
    private void finish(RecoveryStore.Group group,Map<String,String> reservations,Instant deadline,Map<String,Object> body,String request) {
        recovery.renew(group.id(),group.owner());
        var result=orders.create(group.id().toString(),body,request,null);
        var method=(String)body.get("payment_method");
        CheckoutPlaceService.validateOrderResult(group.id(),group.context().plan(),reservations,result,method,deadline);
        tx.executeWithoutResult(s->{
            recovery.assertOwner(group.id(),group.owner());
            store.complete(group.id(),group.buyer(),group.context().plan(),group.context().snapshot(),reservations,result);
        });
    }
    private static boolean hasReleaseIntent(Map<String,Map<String,Object>> steps) {
        return steps.keySet().stream().anyMatch(key->key.startsWith("release-"));
    }
}
