package com.taca.checkout.saga;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.taca.checkout.integration.*;
import com.taca.checkout.platform.*;
import com.taca.checkout.preview.CheckoutPreviewService;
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
@SpringBootTest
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
        when(orders.create(anyString(),anyMap(),anyString(),isNull())).thenAnswer(c->{
            Map<String,Object> body=c.getArgument(1);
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
        });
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
