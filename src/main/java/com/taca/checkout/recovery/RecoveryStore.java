package com.taca.checkout.recovery;

import com.taca.checkout.platform.UuidBinary;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.ObjectMapper;

@Repository
public class RecoveryStore {
    private final JdbcTemplate db;
    private final ObjectMapper json=new ObjectMapper();
    public RecoveryStore(JdbcTemplate db) { this.db=db; }
    public record Group(UUID id,UUID buyer,String owner,int attempts,String deadline,String orderBody,
                        CheckoutContext context,Map<String,Map<String,Object>> steps) {}
    public record CheckoutContext(com.taca.checkout.saga.CheckoutPlan plan,Map<String,Object> snapshot,UUID buyer) {}
    public List<UUID> candidates() {
        return db.query("SELECT id FROM checkout_groups WHERE status IN ('PENDING','RECONCILING') AND recovery_dlq=FALSE AND (recovery_until IS NULL OR recovery_until<=NOW(6)) ORDER BY updated_at LIMIT 20",
                (r,n)->UuidBinary.decode(r.getBytes(1)));
    }
    public boolean claim(UUID id,String owner) {
        return db.update("UPDATE checkout_groups SET recovery_owner=?,recovery_until=DATE_ADD(NOW(6),INTERVAL 60 SECOND) WHERE id=? AND status IN ('PENDING','RECONCILING') AND recovery_dlq=FALSE AND (recovery_until IS NULL OR recovery_until<=NOW(6))",
                owner,UuidBinary.encode(id))==1;
    }
    public void renew(UUID id,String owner) {
        if (db.update("UPDATE checkout_groups SET recovery_until=DATE_ADD(NOW(6),INTERVAL 60 SECOND) WHERE id=? AND recovery_owner=? AND status IN ('PENDING','RECONCILING')",
                UuidBinary.encode(id),owner)!=1) throw new IllegalStateException("Recovery lease lost");
    }
    public Group load(UUID id,String owner) {
        var group=db.queryForMap("SELECT buyer_user_id,reservation_deadline,order_create_request,recovery_attempts FROM checkout_groups WHERE id=? AND recovery_owner=?",
                UuidBinary.encode(id),owner);
        Map<String,Map<String,Object>> steps=new LinkedHashMap<>();
        db.query("SELECT step_key,state,payload,result FROM checkout_saga_steps WHERE checkout_group_id=?",
                r->{ Map<String,Object> step=new HashMap<>();
                    step.put("state",r.getString(2)); step.put("payload",json.readValue(r.getString(3),Map.class));
                    if(r.getString(4)!=null) step.put("result",json.readValue(r.getString(4),Map.class));
                    steps.put(r.getString(1),step); },UuidBinary.encode(id));
        var prepared=(Map<?,?>)steps.get("prepare-order").get("payload");
        var context=json.readValue(json.writeValueAsString(prepared),CheckoutContext.class);
        String body=(String)group.get("order_create_request");
        return new Group(id,UuidBinary.decode((byte[])group.get("buyer_user_id")),owner,
                ((Number)group.get("recovery_attempts")).intValue(),(String)prepared.get("reservation_expires_at"),body,context,steps);
    }
    public void retry(UUID id,String owner,int attempts) {
        int next=attempts+1;
        db.update("UPDATE checkout_groups SET status='RECONCILING',recovery_attempts=?,recovery_dlq=?,recovery_owner=NULL,recovery_until=DATE_ADD(NOW(6),INTERVAL ? SECOND),updated_at=NOW(6) WHERE id=? AND recovery_owner=? AND status IN ('PENDING','RECONCILING')",
                next,next>=30,Math.min(60,1L<<Math.min(next,6)),UuidBinary.encode(id),owner);
    }
    public boolean replay(UUID id) {
        return db.update("UPDATE checkout_groups SET recovery_dlq=FALSE,recovery_attempts=0,recovery_owner=NULL,recovery_until=NULL WHERE id=? AND recovery_dlq=TRUE AND status IN ('PENDING','RECONCILING') AND EXISTS (SELECT 1 FROM checkout_saga_steps s WHERE s.checkout_group_id=checkout_groups.id AND s.step_key='prepare-order' AND JSON_CONTAINS_PATH(s.payload,'one','$.plan'))",
                UuidBinary.encode(id))==1;
    }
    public void assertOwner(UUID id,String owner) {
        var rows=db.queryForList("SELECT recovery_owner FROM checkout_groups WHERE id=? FOR UPDATE",String.class,UuidBinary.encode(id));
        if(rows.size()!=1 || !Objects.equals(rows.getFirst(),owner)) throw new IllegalStateException("Recovery lease lost");
    }
    public void clear(UUID id,String owner) {
        db.update("UPDATE checkout_groups SET recovery_owner=NULL,recovery_until=NULL WHERE id=? AND recovery_owner=?",UuidBinary.encode(id),owner);
    }
}
