package com.taca.checkout.saga;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.taca.checkout.integration.*;
import com.taca.checkout.platform.*;
import com.taca.checkout.preview.CheckoutPreviewService;
import com.taca.checkout.recovery.*;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.utility.DockerImageName;

@Testcontainers
@SpringBootTest(properties={"checkout.recovery.enabled=false","checkout.outbox.enabled=false"})
class CheckoutSagaIT {
    @Container static final MySQLContainer MYSQL=new MySQLContainer("mysql:8.4");
    @Container static final KafkaContainer KAFKA=new KafkaContainer(DockerImageName.parse("apache/kafka:3.9.1"));
    @DynamicPropertySource static void properties(DynamicPropertyRegistry r) {
        r.add("spring.datasource.url",MYSQL::getJdbcUrl);
        r.add("spring.datasource.username",MYSQL::getUsername);
        r.add("spring.datasource.password",MYSQL::getPassword);
        r.add("spring.kafka.bootstrap-servers",KAFKA::getBootstrapServers);
    }
    @Autowired CheckoutPlaceService service;
    @Autowired JdbcTemplate db;
    @Autowired RecoveryStore recovery;
    @Autowired CheckoutSagaStore store;
    @Autowired TransactionTemplate tx;
    @Autowired MeterRegistry metrics;
    @Autowired KafkaTemplate<String,String> kafka;
    @MockitoBean CheckoutPreviewService preview;
    @MockitoBean InventoryClient inventory;
    @MockitoBean OrderClient orders;
    @MockitoBean CartClient carts;
    UUID buyer,shopA,shopB,voucher,freeshop;
    CheckoutPreviewService.Request input;
    Map<String,Object> snapshot;

    @BeforeEach void setup() {
        buyer=id(); shopA=id(); shopB=id(); voucher=id(); freeshop=id();
        seed(voucher,"PLATFORM","FIXED",10000);
        seed(freeshop,"FREESHIP","FREESHIP",5000);
        input=new CheckoutPreviewService.Request("cart",List.of("i1","i2"),id(),List.of(voucher.toString(),freeshop.toString()));
        snapshot=m("cart_id","cart","email","buyer@example.test","address",m("recipient_name","Test","phone","000",
                "line1","Test","ward","Ward","province","Province"),
                "items",List.of(item("i1",shopA,100000),item("i2",shopB,200000)),
                "shops",List.of(m("shop_id",shopA.toString(),"fee",10000,"cod_enabled",true),
                        m("shop_id",shopB.toString(),"fee",10000,"cod_enabled",true)),
                "vouchers",List.of(voucher(voucher,"PLATFORM","FIXED",10000),voucher(freeshop,"FREESHIP","FREESHIP",5000)));
        when(preview.verifyForPlace(eq(buyer),eq(input),eq("token"),anyString(),isNull()))
                .thenReturn(new CheckoutPreviewService.Prepared(Map.of(),snapshot,null,false));
        when(inventory.reserve(anyString(),any(),anyList(),anyString(),anyString(),isNull()))
                .thenAnswer(c->m("reservation_id",id().toString(),"status","RESERVED"));
        when(inventory.release(anyString(),anyString(),anyString(),isNull()))
                .thenAnswer(c->m("reservation_id",c.getArgument(0),"status","RELEASED"));
        when(orders.create(anyString(),anyMap(),anyString(),isNull())).thenAnswer(c->orderResponse(c.getArgument(1)));
    }
    private Map<String,Object> orderResponse(Map<String,Object> body) {
            @SuppressWarnings("unchecked") var children=(List<Map<String,Object>>)body.get("orders");
            var response=children.stream().map(child->{
                @SuppressWarnings("unchecked") var shop=(Map<String,Object>)child.get("shop");
                return m("order_id",child.get("order_id"),"shop_id",shop.get("shop_id"),"reservation_id",child.get("reservation_id"),
                        "order_number","TC-test","status","COD".equals(body.get("payment_method"))?"PENDING_INVENTORY":"PENDING_PAYMENT",
                        "payment_status","COD".equals(body.get("payment_method"))?"PENDING_COD":"PENDING");
            }).toList();
            return m("checkout_group_id",body.get("checkout_group_id"),"orders",response,
                    "payment_next_action",m("type","COD".equals(body.get("payment_method"))?"NONE":"RETRY_LATER"),
                    "reservation_expires_at",body.get("reservation_expires_at"));
    }
    private SagaRecoveryWorker worker() {
        return new SagaRecoveryWorker(recovery,store,inventory,orders,tx,metrics);
    }
    @Test void codAndVnpayCreateSeparateReservationsAndReplay() {
        for (String method:List.of("COD","VNPAY")) {
            buyer=id();
            when(preview.verifyForPlace(eq(buyer),eq(input),eq("token"),anyString(),isNull()))
                    .thenReturn(new CheckoutPreviewService.Prepared(Map.of(),snapshot,null,false));
            String key=method;
            var result=service.place(buyer,key,input,method,"token","req",null);
            UUID group=UUID.fromString((String)result.get("checkout_group_id"));
            assertEquals(2,((List<?>)result.get("orders")).size());
            assertEquals(2,count("checkout_group_orders",group));
            assertEquals(2,count("checkout_group_items",group));
            assertEquals(4,count("checkout_voucher_allocations",group));
            assertEquals(2,count("voucher_redemptions",group));
            assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM outbox_events WHERE aggregate_id=? AND event_type='cart.cleanup'",
                    Integer.class,UuidBinary.encode(group)));
            assertEquals(result,service.place(buyer,key,input,method,"token","req",null));
            var conflict=assertThrows(CheckoutException.class,()->service.place(buyer,key,input,method,"different","req",null));
            assertEquals("CHECKOUT_IDEMPOTENCY_CONFLICT",conflict.code());
        }
        verify(orders,times(2)).create(anyString(),anyMap(),anyString(),isNull());
        verify(inventory,times(4)).reserve(anyString(),any(),anyList(),anyString(),anyString(),isNull());
        verify(carts,times(2)).checkedOut(any(),eq("cart"),anyString(),anyMap(),anyString(),isNull());
    }
    @Test void stockFailureCompensatesAndReplaysWithoutOrder() {
        when(inventory.reserve(anyString(),any(),anyList(),anyString(),anyString(),isNull()))
                .thenReturn(m("reservation_id",id().toString(),"status","RESERVED"))
                .thenThrow(new CheckoutException("CHECKOUT_STOCK_UNAVAILABLE",org.springframework.http.HttpStatus.CONFLICT,"Stock"));
        assertEquals("CHECKOUT_STOCK_UNAVAILABLE",assertThrows(CheckoutException.class,
                ()->service.place(buyer,"fail",input,"COD","token","req",null)).code());
        verify(inventory).release(anyString(),eq("CHECKOUT_FAILED"),eq("req"),isNull());
        verifyNoInteractions(orders);
        assertEquals(0,db.queryForObject("SELECT SUM(used_count) FROM vouchers WHERE id IN (?,?)",Integer.class,
                UuidBinary.encode(voucher),UuidBinary.encode(freeshop)));
        assertEquals("CHECKOUT_STOCK_UNAVAILABLE",assertThrows(CheckoutException.class,
                ()->service.place(buyer,"fail",input,"COD","token","req",null)).code());
    }
    @Test void unknownOrderResultKeepsHoldsAndBlocksReplay() {
        doThrow(new RuntimeException("timeout")).when(orders).create(anyString(),anyMap(),anyString(),isNull());
        assertEquals("CHECKOUT_IN_PROGRESS",assertThrows(CheckoutException.class,
                ()->service.place(buyer,"timeout",input,"VNPAY","token","req",null)).code());
        assertEquals("CHECKOUT_IN_PROGRESS",assertThrows(CheckoutException.class,
                ()->service.place(buyer,"timeout",input,"VNPAY","token","req",null)).code());
        verify(orders,times(1)).create(anyString(),anyMap(),anyString(),isNull());
        verify(inventory,never()).release(anyString(),anyString(),anyString(),isNull());
        assertEquals("RECONCILING",db.queryForObject("SELECT status FROM checkout_groups WHERE buyer_user_id=? AND idempotency_key='timeout'",
                String.class,UuidBinary.encode(buyer)));
    }
    @Test void rejectedOrderRequiresFenceBeforeCompensation() {
        doThrow(new UpstreamHttp.UpstreamFailure(400,"ORDER_INVALID_INPUT")).when(orders).create(anyString(),anyMap(),anyString(),isNull());
        when(orders.abort(anyString(),anyString(),isNull())).thenReturn(m("status","ABORTED"));
        assertEquals("CHECKOUT_DEPENDENCY_UNAVAILABLE",assertThrows(CheckoutException.class,
                ()->service.place(buyer,"reject",input,"COD","token","req",null)).code());
        var sequence=inOrder(orders,inventory);
        sequence.verify(orders).create(anyString(),anyMap(),anyString(),isNull());
        sequence.verify(orders).abort(anyString(),anyString(),isNull());
        sequence.verify(inventory,times(2)).release(anyString(),eq("CHECKOUT_FAILED"),anyString(),isNull());
        assertEquals(0,db.queryForObject("SELECT SUM(used_count) FROM vouchers WHERE id IN (?,?)",Integer.class,
                UuidBinary.encode(voucher),UuidBinary.encode(freeshop)));
    }
    @Test void cartFailureLeavesDurableCleanupAndReturnsSuccess() {
        doThrow(new RuntimeException("cart down")).when(carts).checkedOut(any(),eq("cart"),anyString(),anyMap(),anyString(),isNull());
        var result=service.place(buyer,"cart-down",input,"COD","token","req",null);
        UUID group=UUID.fromString((String)result.get("checkout_group_id"));
        assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM outbox_events WHERE aggregate_id=? AND event_type='cart.cleanup' AND published_at IS NULL",
                Integer.class,UuidBinary.encode(group)));
    }
    @Test void restartReplaysExactOrderBodyAndCompletes() {
        doThrow(new RuntimeException("response lost")).doAnswer(c->orderResponse(c.getArgument(1)))
                .when(orders).create(anyString(),anyMap(),anyString(),isNull());
        assertThrows(CheckoutException.class,()->service.place(buyer,"lost",input,"VNPAY","token","req",null));
        UUID group=store.find(buyer,"lost").orElseThrow().id();
        db.update("UPDATE checkout_groups SET recovery_until=NULL WHERE id=?",UuidBinary.encode(group));
        assertTrue(recovery.claim(group,"worker"));
        worker().recover(recovery.load(group,"worker"));
        var calls=org.mockito.ArgumentCaptor.forClass(Map.class);
        verify(orders,times(2)).create(eq(group.toString()),calls.capture(),anyString(),isNull());
        var json=new tools.jackson.databind.ObjectMapper();
        assertEquals(json.readTree(json.writeValueAsString(calls.getAllValues().getFirst())),
                json.readTree(json.writeValueAsString(calls.getAllValues().getLast())));
        assertEquals("ORDERS_CREATED",store.find(buyer,"lost").orElseThrow().status());
        verify(inventory,times(2)).reserve(anyString(),any(),anyList(),anyString(),anyString(),isNull());
        assertNotNull(service.place(buyer,"lost",input,"VNPAY","token","req",null));
    }
    @Test void lostReserveResponseReusesSameKeyAndPayload() {
        doThrow(new RuntimeException("lost reserve response"))
                .doReturn(m("reservation_id",id().toString(),"status","RESERVED"))
                .when(inventory).reserve(anyString(),any(),anyList(),anyString(),anyString(),isNull());
        assertThrows(CheckoutException.class,()->service.place(buyer,"reserve-lost",input,"COD","token","req",null));
        UUID group=store.find(buyer,"reserve-lost").orElseThrow().id();
        db.update("UPDATE checkout_groups SET recovery_dlq=TRUE WHERE id=?",UuidBinary.encode(group));
        assertTrue(recovery.replay(group));
        db.update("UPDATE checkout_groups SET recovery_until=NULL WHERE id=?",UuidBinary.encode(group));
        assertTrue(recovery.claim(group,"worker"));
        worker().recover(recovery.load(group,"worker"));
        var calls=org.mockito.ArgumentCaptor.forClass(String.class);
        verify(inventory,times(3)).reserve(anyString(),any(),anyList(),calls.capture(),anyString(),isNull());
        assertEquals(calls.getAllValues().getFirst(),calls.getAllValues().get(1));
        assertEquals("ORDERS_CREATED",store.find(buyer,"reserve-lost").orElseThrow().status());
    }
    @Test void statusUsesCurrentOrderActionAndChecksOwnership() {
        var result=service.place(buyer,"status",input,"VNPAY","token","req",null);
        UUID group=UUID.fromString((String)result.get("checkout_group_id"));
        when(orders.lookup(eq(group.toString()),anyString(),isNull())).thenReturn(
                m("orders",List.of(),"payment_next_action",m("type","VNPAY_QR","payment_url","https://example.test/qr")));
        var request=new org.springframework.mock.web.MockHttpServletRequest();
        request.setAttribute(ActorContext.ATTRIBUTE,new ActorContext(buyer,null,null,null));
        request.setAttribute("checkout.request_id","req");
        var controller=new CheckoutStatusController(db,orders);
        var data=(Map<?,?>)controller.status(group,request).get("data");
        assertEquals("VNPAY_QR",((Map<?,?>)data.get("payment_next_action")).get("type"));
        request.setAttribute(ActorContext.ATTRIBUTE,new ActorContext(id(),null,null,null));
        assertEquals("CHECKOUT_GROUP_NOT_FOUND",assertThrows(CheckoutException.class,()->controller.status(group,request)).code());
    }
    @Test void abortTimeoutNeverReleasesThenAbortedCompensates() {
        doThrow(new RuntimeException("lost")).when(orders).create(anyString(),anyMap(),anyString(),isNull());
        assertThrows(CheckoutException.class,()->service.place(buyer,"abort",input,"COD","token","req",null));
        UUID group=store.find(buyer,"abort").orElseThrow().id();
        db.update("UPDATE checkout_groups SET recovery_until=NULL WHERE id=?",UuidBinary.encode(group));
        db.update("UPDATE checkout_saga_steps SET payload=JSON_SET(payload,'$.reservation_expires_at','2000-01-01T00:00:00Z') WHERE checkout_group_id=? AND step_key='prepare-order'",UuidBinary.encode(group));
        assertTrue(recovery.claim(group,"worker"));
        when(orders.abort(anyString(),anyString(),isNull())).thenThrow(new RuntimeException("timeout"));
        assertThrows(RuntimeException.class,()->worker().recover(recovery.load(group,"worker")));
        verify(inventory,never()).release(anyString(),anyString(),anyString(),isNull());
        doReturn(m("status","ABORTED")).when(orders).abort(anyString(),anyString(),isNull());
        worker().recover(recovery.load(group,"worker"));
        assertEquals("FAILED",store.find(buyer,"abort").orElseThrow().status());
        verify(inventory,times(2)).release(anyString(),eq("CHECKOUT_FAILED"),anyString(),isNull());
    }
    @Test void outboxPublishesVoucherAndReplaysCartDlq() {
        db.update("UPDATE outbox_events SET published_at=NOW(6) WHERE published_at IS NULL");
        doThrow(new RuntimeException("cart down")).when(carts).checkedOut(any(),eq("cart"),anyString(),anyMap(),anyString(),isNull());
        var result=service.place(buyer,"outbox",input,"COD","token","req",null);
        UUID group=UUID.fromString((String)result.get("checkout_group_id"));
        UUID event=db.queryForObject("SELECT event_id FROM outbox_events WHERE aggregate_id=? AND event_type='cart.cleanup'",
                (r,n)->UuidBinary.decode(r.getBytes(1)),UuidBinary.encode(group));
        var worker=new OutboxWorker(db,kafka,carts,metrics);
        ReflectionTestUtils.setField(worker,"enabled",true);
        for(int n=0;n<3;n++) {
            db.update("UPDATE outbox_events SET next_attempt_at=NULL WHERE event_id=?",UuidBinary.encode(event));
            worker.poll();
        }
        assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM outbox_events WHERE event_id=? AND dlq_at IS NOT NULL",
                Integer.class,UuidBinary.encode(event)));
        assertEquals(2,db.queryForObject("SELECT COUNT(*) FROM outbox_events WHERE event_type='voucher.redeemed' AND published_at IS NOT NULL AND aggregate_id IN (?,?)",
                Integer.class,UuidBinary.encode(voucher),UuidBinary.encode(freeshop)));
        assertTrue(worker.replay(event));
        doReturn(Map.of()).when(carts).checkedOut(any(),eq("cart"),anyString(),anyMap(),anyString(),isNull());
        worker.poll();
        assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM outbox_events WHERE event_id=? AND published_at IS NOT NULL",
                Integer.class,UuidBinary.encode(event)));
        verify(carts,atLeast(1)).checkedOut(eq(buyer),eq("cart"),eq(group.toString()),
                argThat(m->m.size()==2 && m.get("i1")==1L && m.get("i2")==1L),anyString(),isNull());
    }
    @Test void concurrentSameKeyHasOneOwner() throws Exception {
        CountDownLatch entered=new CountDownLatch(1),resume=new CountDownLatch(1);
        when(inventory.reserve(anyString(),any(),anyList(),anyString(),anyString(),isNull())).thenAnswer(c->{
            entered.countDown();
            if (!resume.await(10,TimeUnit.SECONDS)) throw new IllegalStateException();
            return m("reservation_id",id().toString(),"status","RESERVED");
        });
        try (var pool=Executors.newFixedThreadPool(2)) {
            var first=pool.submit(()->service.place(buyer,"race",input,"COD","token","req",null));
            try {
                assertTrue(entered.await(10,TimeUnit.SECONDS));
                assertEquals("CHECKOUT_IN_PROGRESS",assertThrows(CheckoutException.class,
                        ()->service.place(buyer,"race",input,"COD","token","req",null)).code());
            } finally { resume.countDown(); }
            assertNotNull(first.get(15,TimeUnit.SECONDS));
        }
        verify(orders,times(1)).create(anyString(),anyMap(),anyString(),isNull());
    }
    private int count(String table,UUID group) {
        return db.queryForObject("SELECT COUNT(*) FROM "+table+" WHERE checkout_group_id=?",Integer.class,UuidBinary.encode(group));
    }
    private void seed(UUID id,String scope,String type,long amount) {
        db.update("INSERT INTO vouchers (id,code,scope,discount_type,value,min_order,starts_at,expires_at,status,created_by,version,created_at,updated_at) VALUES (?,?,?,?,?,0,DATE_SUB(NOW(6),INTERVAL 1 DAY),DATE_ADD(NOW(6),INTERVAL 1 DAY),'ACTIVE',?,1,NOW(6),NOW(6))",
                UuidBinary.encode(id),"V"+id.toString().replace("-","").substring(0,20),scope,type,amount,UuidBinary.encode(buyer));
    }
    private Map<String,Object> item(String id,UUID shop,long price) {
        return m("item_id",id,"product_id",id().toString(),"sku_id",id().toString(),"shop_id",shop.toString(),
                "shop_name","Shop","title","Product","variant",null,"seller_sku",null,"price",price,"quantity",1,"tax_bps",1000,"revision",1);
    }
    private Map<String,Object> voucher(UUID id,String scope,String type,long value) {
        return m("id",id.toString(),"code",scope,"scope",scope,"shop_id",null,"type",type,"value",value,"min_order",0,"max",null,"version",1);
    }
    private static UUID id() { return UuidV7.generate(); }
    private static Map<String,Object> m(Object... args) { return CheckoutPlan.map(args); }
}
