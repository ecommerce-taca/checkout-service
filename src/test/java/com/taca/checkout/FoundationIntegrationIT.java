package com.taca.checkout;

import static org.junit.jupiter.api.Assertions.*;
import com.taca.checkout.platform.UuidBinary;
import com.taca.checkout.platform.UuidV7;
import com.taca.checkout.voucher.VoucherRedemptionService;
import com.taca.checkout.voucher.VoucherCartClient;
import com.taca.checkout.voucher.PreviewVoucherReader;
import com.taca.checkout.platform.CheckoutException;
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
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import static org.mockito.Mockito.when;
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
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;

@Testcontainers
@AutoConfigureMockMvc
@SpringBootTest(properties = {"checkout.security.internal-token=test-internal", "checkout.security.gateway-token=test-gateway",
        "checkout.recovery.enabled=false", "checkout.outbox.enabled=false"})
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
    @Autowired PreviewVoucherReader previewVouchers;
    @Autowired com.taca.checkout.recovery.RecoveryMetrics recoveryMetrics;
    @Autowired io.micrometer.core.instrument.MeterRegistry meters;
    @MockitoBean VoucherCartClient voucherCart;

    @Test void recoveryMetricsRefreshAndScrapeRequiresInternalToken() throws Exception {
        recoveryMetrics.refresh();
        assertTrue(meters.get("checkout.recovery.last.refresh.seconds").gauge().value()>0);
        http.perform(get("/actuator/prometheus")).andExpect(status().isUnauthorized());
        http.perform(get("/actuator/prometheus").header("X-Internal-Service-Token","test-internal"))
                .andExpect(status().isOk());
    }

    private void group(UUID id, UUID buyer) {
        jdbc.update("INSERT INTO checkout_groups (id,buyer_user_id,cart_id,idempotency_key,request_hash,payment_method,status,voucher_ids,grand_total,created_at,updated_at) VALUES (?,?,?,? ,?,'COD','PENDING','[]',0,NOW(6),NOW(6))",
                UuidBinary.encode(id),UuidBinary.encode(buyer),"cart-"+id,id.toString(),"0".repeat(64));
    }
    private void voucher(UUID id, int limit) {
        jdbc.update("INSERT INTO vouchers (id,code,scope,shop_id,discount_type,value,min_order,usage_limit,used_count,starts_at,expires_at,status,created_by,version,created_at,updated_at) VALUES (?,?,'PLATFORM',NULL,'FIXED',100,0,?,0,DATE_SUB(NOW(6),INTERVAL 1 DAY),DATE_ADD(NOW(6),INTERVAL 1 DAY),'ACTIVE',?,1,NOW(6),NOW(6))",
                UuidBinary.encode(id),"V"+id.toString().replace("-", "").substring(0,20),limit,UuidBinary.encode(UuidV7.generate()));
    }

    @Test void previewVoucherReadsWithoutHoldingAndChecksSlots() {
        UUID buyer=UuidV7.generate(), first=UuidV7.generate(), second=UuidV7.generate(), exhausted=UuidV7.generate();
        voucher(first,2); voucher(second,2); voucher(exhausted,0);
        var result=previewVouchers.read(buyer,List.of(first.toString()));
        assertEquals(1,result.entries().size());
        var unavailable=previewVouchers.read(buyer,List.of(exhausted.toString()));
        assertEquals(1,unavailable.warnings().size());
        assertEquals("VOUCHER_NOT_APPLICABLE",unavailable.warnings().getFirst().get("code"));
        assertEquals("CHECKOUT_VOUCHER_SLOT_CONFLICT",assertThrows(CheckoutException.class,
                ()->previewVouchers.read(buyer,List.of(first.toString(),second.toString()))).code());
        assertEquals("CHECKOUT_VOUCHER_INVALID",assertThrows(CheckoutException.class,
                ()->previewVouchers.read(buyer,List.of(UuidV7.generate().toString()))).code());
        assertEquals(0,jdbc.queryForObject("SELECT used_count FROM vouchers WHERE id=?",Integer.class,UuidBinary.encode(first)));
        assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM voucher_redemptions WHERE voucher_id=?",Integer.class,UuidBinary.encode(first)));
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

    @Test void voucherContentionNeverExceedsLimit() throws Exception {
        UUID voucher=UuidV7.generate();
        voucher(voucher,5);
        var buyers=new java.util.ArrayList<UUID>();
        var groups=new java.util.ArrayList<UUID>();
        for (int i=0;i<32;i++) {
            UUID buyer=UuidV7.generate(), group=UuidV7.generate();
            buyers.add(buyer); groups.add(group); group(group,buyer);
        }
        var start=new CountDownLatch(1);
        try (var workers=Executors.newFixedThreadPool(16)) {
            var results=new java.util.ArrayList<Future<Boolean>>();
            for (int i=0;i<groups.size();i++) {
                UUID group=groups.get(i), buyer=buyers.get(i);
                results.add(workers.submit(()->attemptHold(start,group,buyer,voucher)));
            }
            start.countDown();
            int won=0;
            for (var result:results) if (result.get()) won++;
            assertEquals(5,won);
        }
        assertEquals(5,jdbc.queryForObject("SELECT used_count FROM vouchers WHERE id=?",Integer.class,UuidBinary.encode(voucher)));
        assertEquals(5,jdbc.queryForObject("SELECT COUNT(*) FROM voucher_redemptions WHERE voucher_id=? AND status='HELD'",Integer.class,UuidBinary.encode(voucher)));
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
        long deadline=System.nanoTime()+java.time.Duration.ofSeconds(30).toNanos();
        int ready;
        do {
            ready=http.perform(get("/health/ready")).andReturn().getResponse().getStatus();
            if(ready==200) break;
            Thread.sleep(500);
        } while(System.nanoTime()<deadline);
        assertEquals(200,ready,"MySQL and Kafka must become ready");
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

    @Test void sellerAndAdminVoucherCrudSecurityAndPublicDiscovery() throws Exception {
        UUID seller=UuidV7.generate(), shop=UuidV7.generate(), admin=UuidV7.generate();
        String shopBody="""
                {"code":" shop10 ","discount_type":"PERCENT","value":10,"max_discount_amount":10000,
                 "min_order":100,"usage_limit":2,"starts_at":"2025-01-01T00:00:00Z","expires_at":"2030-01-01T00:00:00Z"}
                """;
        String adminBody="""
                {"code":"free50","scope":"FREESHIP","discount_type":"PERCENT","value":50,
                 "max_discount_amount":20000,"min_order":0,"usage_limit":20,
                 "starts_at":"2025-01-01T00:00:00Z","expires_at":"2030-01-01T00:00:00Z"}
                """;
        String sellerPath="/api/v1/seller/vouchers";
        var create=http.perform(post(sellerPath).contentType(MediaType.APPLICATION_JSON).content(shopBody)
                .header("X-Gateway-Service-Token","test-gateway").header("X-User-ID",seller)
                .header("X-User-Roles","SELLER").header("X-User-Shop-Scope",shop))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.data.code").value("SHOP10"))
                .andExpect(jsonPath("$.data.scope").value("SHOP"))
                .andReturn();
        String id=new tools.jackson.databind.ObjectMapper().readTree(create.getResponse().getContentAsString()).get("data").get("voucher_id").asString();
        http.perform(get("/api/v1/vouchers").header("X-Gateway-Service-Token","test-gateway"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data[0].eligible").doesNotExist());
        http.perform(post(sellerPath).contentType(MediaType.APPLICATION_JSON).content(shopBody)
                .header("X-Gateway-Service-Token","test-gateway").header("X-User-ID",seller)
                .header("X-User-Roles","SELLER").header("X-User-Shop-Scope",shop))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.error.code").value("CHECKOUT_VOUCHER_CODE_EXISTS"));
        http.perform(post("/api/v1/admin/vouchers").contentType(MediaType.APPLICATION_JSON).content(adminBody)
                .header("X-Gateway-Service-Token","test-gateway").header("X-User-ID",admin)
                .header("X-User-Roles","ADMIN").header("X-User-Permissions","VOUCHER_MANAGE"))
                .andExpect(status().isForbidden());
        http.perform(post("/api/v1/admin/vouchers").contentType(MediaType.APPLICATION_JSON).content(adminBody)
                .header("X-Gateway-Service-Token","test-gateway").header("X-User-ID",admin)
                .header("X-User-Roles","ADMIN").header("X-User-Permissions","VOUCHER_MANAGE")
                .header("X-MFA-Step-Up","true"))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.data.scope").value("FREESHIP"));
        http.perform(delete(sellerPath+"/"+id).contentType(MediaType.APPLICATION_JSON).content("{\"version\":1}")
                .header("X-Gateway-Service-Token","test-gateway").header("X-User-ID",seller)
                .header("X-User-Roles","SELLER").header("X-User-Shop-Scope",shop))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("INACTIVE"));
    }

    @Test void buyerValidateAmbiguousCodeAndCartEligibility() throws Exception {
        UUID buyer=UuidV7.generate(), shopA=UuidV7.generate(), shopB=UuidV7.generate();
        UUID a=UuidV7.generate(), b=UuidV7.generate();
        shopVoucher(a,"SAVE10",shopA); shopVoucher(b,"SAVE10",shopB);
        String cartId=UuidV7.generate().toString();
        when(voucherCart.read(org.mockito.ArgumentMatchers.eq(buyer),org.mockito.ArgumentMatchers.eq(cartId),
                org.mockito.ArgumentMatchers.isNull(),org.mockito.ArgumentMatchers.nullable(String.class)))
                .thenReturn(new VoucherCartClient.Cart(List.of(
                        new VoucherCartClient.CartItem("item-a",shopA.toString(),1000),
                        new VoucherCartClient.CartItem("item-b",shopB.toString(),2000))));
        http.perform(get("/api/v1/vouchers/validate").param("code","SAVE10").param("cart_id",cartId)
                .header("X-Gateway-Service-Token","test-gateway").header("X-User-ID",buyer))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.reason").value("AMBIGUOUS_CODE"))
                .andExpect(jsonPath("$.data.candidates.length()").value(2));
        http.perform(get("/api/v1/vouchers/validate").param("code","SAVE10").param("cart_id",cartId)
                .param("shop_id",shopA.toString()).header("X-Gateway-Service-Token","test-gateway").header("X-User-ID",buyer))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.valid").value(true))
                .andExpect(jsonPath("$.data.discount_amount").value(100));
        http.perform(get("/api/v1/vouchers").param("cart_id",cartId).param("scope","SHOP")
                .header("X-Gateway-Service-Token","test-gateway").header("X-User-ID",buyer))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data[0].eligible").value(true));
    }
    private void shopVoucher(UUID id,String code,UUID shop) {
        jdbc.update("INSERT INTO vouchers (id,code,scope,shop_id,discount_type,value,min_order,usage_limit,used_count,starts_at,expires_at,status,created_by,version,created_at,updated_at) VALUES (?,?,'SHOP',?,'PERCENT',10,0,10,0,DATE_SUB(NOW(6),INTERVAL 1 DAY),DATE_ADD(NOW(6),INTERVAL 1 DAY),'ACTIVE',?,1,NOW(6),NOW(6))",
                UuidBinary.encode(id),code,UuidBinary.encode(shop),UuidBinary.encode(UuidV7.generate()));
    }
}
