package com.taca.checkout;

import static org.junit.jupiter.api.Assertions.*;
import com.taca.checkout.platform.UuidBinary;
import com.taca.checkout.platform.UuidV7;
import com.taca.checkout.voucher.VoucherRedemptionService;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.utility.DockerImageName;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@Testcontainers
@AutoConfigureMockMvc
@SpringBootTest(properties = {"checkout.security.internal-token=test-internal", "checkout.security.gateway-token=test-gateway"})
class FoundationIntegrationIT {
    @Container static final MySQLContainer MYSQL = new MySQLContainer("mysql:8.4");
    @Container static final KafkaContainer KAFKA = new KafkaContainer(DockerImageName.parse("apache/kafka:3.9.1"));
    @DynamicPropertySource
    static void dependencies(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", MYSQL::getJdbcUrl);
        registry.add("spring.datasource.username", MYSQL::getUsername);
        registry.add("spring.datasource.password", MYSQL::getPassword);
        registry.add("spring.kafka.bootstrap-servers", KAFKA::getBootstrapServers);
    }
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate transactions;
    @Autowired MockMvc http;
    @Autowired VoucherRedemptionService redemptions;

    private void group(UUID id, UUID buyer) {
        jdbc.update("INSERT INTO checkout_groups (id,buyer_user_id,cart_id,idempotency_key,request_hash,payment_method,status,voucher_ids,grand_total,created_at,updated_at) VALUES (?,?,?,? ,?,'COD','PENDING','[]',0,NOW(6),NOW(6))",
                UuidBinary.encode(id),UuidBinary.encode(buyer),"cart-"+id,id.toString(),"0".repeat(64));
    }
    private void voucher(UUID id, int limit) {
        jdbc.update("INSERT INTO vouchers (id,code,scope,shop_id,discount_type,value,min_order,usage_limit,used_count,starts_at,expires_at,status,created_by,version,created_at,updated_at) VALUES (?,?,'PLATFORM',NULL,'FIXED',100,0,?,0,DATE_SUB(NOW(6),INTERVAL 1 DAY),DATE_ADD(NOW(6),INTERVAL 1 DAY),'ACTIVE',?,1,NOW(6),NOW(6))",
                UuidBinary.encode(id),"V"+id.toString().replace("-", "").substring(0,20),limit,UuidBinary.encode(UuidV7.generate()));
    }

    @Test void voucherLastSlotConcurrentHoldAndRelease() throws Exception {
        UUID id=UuidV7.generate(), a=UuidV7.generate(), b=UuidV7.generate(), ga=UuidV7.generate(), gb=UuidV7.generate();
        voucher(id,1); group(ga,a); group(gb,b);
        CountDownLatch start=new CountDownLatch(1);
        try (var workers=Executors.newFixedThreadPool(2)) {
            Future<Boolean> first=workers.submit(()->attemptHold(start,ga,a,id));
            Future<Boolean> second=workers.submit(()->attemptHold(start,gb,b,id));
            start.countDown();
            assertNotEquals(first.get(),second.get());
        }
        assertEquals(1,jdbc.queryForObject("SELECT used_count FROM vouchers WHERE id=?",Integer.class,UuidBinary.encode(id)));
        UUID winning=jdbc.query("SELECT checkout_group_id FROM voucher_redemptions WHERE voucher_id=? AND status='HELD'",
                (rs,n)->UuidBinary.decode(rs.getBytes(1)),UuidBinary.encode(id)).getFirst();
        redemptions.hold(winning,winning.equals(ga)?a:b,Map.of(id,100L));
        redemptions.release(winning,List.of(id));
        redemptions.release(winning,List.of(id));
        assertEquals(0,jdbc.queryForObject("SELECT used_count FROM vouchers WHERE id=?",Integer.class,UuidBinary.encode(id)));
    }
    private boolean attemptHold(CountDownLatch start, UUID group, UUID buyer, UUID id) throws Exception {
        start.await();
        try { redemptions.hold(group,buyer,Map.of(id,100L)); return true; }
        catch (com.taca.checkout.platform.CheckoutException e) {
            assertEquals("CHECKOUT_VOUCHER_LIMIT_REACHED",e.code()); return false;
        }
    }
    @Test void voucherSameBuyerAndAtomicRollback() {
        UUID buyer=UuidV7.generate(), first=UuidV7.generate(), second=UuidV7.generate();
        UUID voucher=UuidV7.generate(), exhausted=UuidV7.generate();
        group(first,buyer); group(second,buyer); voucher(voucher,2); voucher(exhausted,0);
        redemptions.hold(first,buyer,Map.of(voucher,100L));
        com.taca.checkout.platform.CheckoutException duplicate=assertThrows(com.taca.checkout.platform.CheckoutException.class,
                ()->redemptions.hold(second,buyer,Map.of(voucher,100L)));
        assertEquals("CHECKOUT_VOUCHER_LIMIT_REACHED",duplicate.code());
        UUID lower=voucher.compareTo(exhausted)<0?voucher:exhausted;
        UUID higher=voucher.compareTo(exhausted)<0?exhausted:voucher;
        UUID otherBuyer=UuidV7.generate(), third=UuidV7.generate(); group(third,otherBuyer);
        assertThrows(com.taca.checkout.platform.CheckoutException.class,
                ()->redemptions.hold(third,otherBuyer,Map.of(lower,100L,higher,100L)));
        assertEquals(1,jdbc.queryForObject("SELECT used_count FROM vouchers WHERE id=?",Integer.class,UuidBinary.encode(voucher)));
        assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM voucher_redemptions WHERE checkout_group_id=?",Integer.class,UuidBinary.encode(third)));
        redemptions.release(first,List.of(voucher));
        redemptions.hold(second,buyer,Map.of(voucher,100L));
        UUID order=UuidV7.generate();
        redemptions.redeem(second,Map.of(voucher,order));
        redemptions.redeem(second,Map.of(voucher,order));
        assertEquals("REDEEMED",jdbc.queryForObject("SELECT status FROM voucher_redemptions WHERE voucher_id=? AND checkout_group_id=?",
                String.class,UuidBinary.encode(voucher),UuidBinary.encode(second)));
        redemptions.release(second,List.of(voucher));
        redemptions.release(second,List.of(voucher));
        assertEquals(0,jdbc.queryForObject("SELECT used_count FROM vouchers WHERE id=?",Integer.class,UuidBinary.encode(voucher)));
    }

    @Test void migrationHealthAndTransactionalOutbox() throws Exception {
        http.perform(get("/health/live")).andExpect(status().isOk());
        http.perform(get("/health/ready")).andExpect(status().isOk());
        UUID group = UuidV7.generate(), buyer = UuidV7.generate(), event = UuidV7.generate();
        transactions.executeWithoutResult(status -> {
            jdbc.update("INSERT INTO checkout_groups (id,buyer_user_id,cart_id,idempotency_key,request_hash,payment_method,status,voucher_ids,grand_total,created_at,updated_at) VALUES (?,?,?,?,?,'COD','PENDING','[]',0,?,?)",
                    UuidBinary.encode(group), UuidBinary.encode(buyer), "cart-test", group.toString(), "0".repeat(64),
                    Timestamp.from(Instant.now()), Timestamp.from(Instant.now()));
            jdbc.update("INSERT INTO outbox_events (event_id,aggregate_type,aggregate_id,event_type,schema_version,payload,occurred_at) VALUES (?,'CHECKOUT',?,'foundation.test',1,'{}',?)",
                    UuidBinary.encode(event), UuidBinary.encode(group), Timestamp.from(Instant.now()));
        });
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM checkout_groups WHERE id=?", Integer.class, UuidBinary.encode(group)));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM outbox_events WHERE event_id=?", Integer.class, UuidBinary.encode(event)));
    }

    @Test void internalRoutesRequireToken() throws Exception {
        http.perform(get("/api/v1/internal/probe")).andExpect(status().isUnauthorized());
        http.perform(get("/api/v1/internal/probe").header("X-Internal-Service-Token","wrong"))
                .andExpect(status().isUnauthorized());
        http.perform(get("/api/v1/internal/probe").header("X-Internal-Service-Token","test-internal"))
                .andExpect(status().isNotFound());
        http.perform(get("/api/v1/checkout/preview").header("X-User-ID",UUID.randomUUID()))
                .andExpect(status().isUnauthorized());
    }
}
