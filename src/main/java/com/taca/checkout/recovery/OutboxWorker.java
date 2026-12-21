package com.taca.checkout.recovery;

import com.taca.checkout.integration.CartClient;
import com.taca.checkout.platform.UuidBinary;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.*;
import java.util.concurrent.TimeUnit;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.beans.factory.annotation.Value;
import tools.jackson.databind.ObjectMapper;

@Component
public class OutboxWorker {
    @Value("${checkout.outbox.enabled:true}") private boolean enabled;
    private final JdbcTemplate db;
    private final KafkaTemplate<String,String> kafka;
    private final CartClient carts;
    private final MeterRegistry metrics;
    private final ObjectMapper json=new ObjectMapper();
    public OutboxWorker(JdbcTemplate db,KafkaTemplate<String,String> kafka,CartClient carts,MeterRegistry metrics) {
        this.db=db; this.kafka=kafka; this.carts=carts; this.metrics=metrics;
    }
    record Event(UUID id,UUID aggregate,String type,String payload,String occurred,int attempts) {}
    @Scheduled(fixedDelayString="${checkout.outbox.poll-ms:2000}")
    public void poll() {
        if(!enabled) return;
        var ids=db.query("SELECT event_id FROM outbox_events WHERE published_at IS NULL AND dlq_at IS NULL AND (next_attempt_at IS NULL OR next_attempt_at<=NOW(6)) AND (lease_until IS NULL OR lease_until<=NOW(6)) AND event_type IN ('cart.cleanup','voucher.redeemed','voucher.released') ORDER BY occurred_at LIMIT 20",
                (r,n)->UuidBinary.decode(r.getBytes(1)));
        for(UUID id:ids) {
            String owner=UUID.randomUUID().toString();
            if(db.update("UPDATE outbox_events SET lease_owner=?,lease_until=DATE_ADD(NOW(6),INTERVAL 60 SECOND) WHERE event_id=? AND published_at IS NULL AND dlq_at IS NULL AND (lease_until IS NULL OR lease_until<=NOW(6))",
                    owner,UuidBinary.encode(id))!=1) continue;
            Event e=db.queryForObject("SELECT aggregate_id,event_type,payload,occurred_at,attempt_count FROM outbox_events WHERE event_id=?",
                    (r,n)->new Event(id,UuidBinary.decode(r.getBytes(1)),r.getString(2),r.getString(3),
                            r.getTimestamp(4).toInstant().toString(),r.getInt(5)),UuidBinary.encode(id));
            try {
                if(e.type().equals("cart.cleanup")) {
                    var p=json.readTree(e.payload());
                    Map<String,Long> revisions=new LinkedHashMap<>();
                    p.path("expected_item_revisions").properties().forEach(x->revisions.put(x.getKey(),x.getValue().asLong()));
                    carts.checkedOut(UUID.fromString(p.path("buyer_user_id").asString()),p.path("cart_id").asString(),
                            p.path("checkout_group_id").asString(),revisions,"cleanup-"+id,null);
                } else {
                    var envelope=Map.of("event_id",id.toString(),"event_type",e.type(),"schema_version",1,
                            "occurred_at",e.occurred(),"aggregate_type","VOUCHER","aggregate_id",e.aggregate().toString(),
                            "payload",json.readTree(e.payload()));
                    kafka.send("voucher.events.v1",e.aggregate().toString(),json.writeValueAsString(envelope)).get(5,TimeUnit.SECONDS);
                }
                db.update("UPDATE outbox_events SET published_at=NOW(6),lease_owner=NULL,lease_until=NULL WHERE event_id=? AND lease_owner=?",
                        UuidBinary.encode(id),owner);
                metrics.counter("checkout.outbox","result","delivered").increment();
            } catch(Exception failure) {
                int attempts=e.attempts()+1;
                db.update("UPDATE outbox_events SET attempt_count=?,last_error='DELIVERY_FAILED',dlq_at=IF(? >= 3,NOW(6),NULL),next_attempt_at=DATE_ADD(NOW(6),INTERVAL ? SECOND),lease_owner=NULL,lease_until=NULL WHERE event_id=? AND lease_owner=?",
                        attempts,attempts,2L << Math.min(attempts-1,5),UuidBinary.encode(id),owner);
                metrics.counter("checkout.outbox","result",attempts>=3?"dlq":"retry").increment();
                if(attempts>=3 && !e.type().equals("cart.cleanup")) {
                    try {
                        kafka.send("checkout-service.outbox.dlq.v1",id.toString(),
                                json.writeValueAsString(Map.of("event_id",id.toString(),"event_type",e.type(),"reason","DELIVERY_FAILED")))
                                .get(5,TimeUnit.SECONDS);
                    } catch(Exception ignored) { /* Database DLQ remains available for replay. */ }
                }
            }
        }
    }
    public boolean replay(UUID id) {
        return db.update("UPDATE outbox_events SET dlq_at=NULL,attempt_count=0,next_attempt_at=NULL,lease_owner=NULL,lease_until=NULL,last_error=NULL WHERE event_id=? AND dlq_at IS NOT NULL AND published_at IS NULL",
                UuidBinary.encode(id))==1;
    }
}
