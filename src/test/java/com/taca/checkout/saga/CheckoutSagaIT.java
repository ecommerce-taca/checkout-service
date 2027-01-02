package com.taca.checkout.saga;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.taca.checkout.integration.*;
import com.taca.checkout.platform.*;
import com.taca.checkout.preview.CheckoutPreviewService;
import com.taca.checkout.recovery.*;
import com.taca.checkout.voucher.*;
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
    @Autowired VoucherRecalculateService recalculate;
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
    record RecalcFixture(UUID group,UUID a,UUID b,UUID shopVoucher) {}
    private RecalcFixture golden(long min) { return golden(min,"COD"); }
    @SuppressWarnings("unchecked")
    private RecalcFixture golden(long min,String method) {
        UUID shopVoucher=id();
        db.update("INSERT INTO vouchers (id,code,scope,shop_id,discount_type,value,min_order,starts_at,expires_at,status,created_by,version,created_at,updated_at) VALUES (?,?,'SHOP',?,'FIXED',300000,0,DATE_SUB(NOW(6),INTERVAL 1 DAY),DATE_ADD(NOW(6),INTERVAL 1 DAY),'ACTIVE',?,1,NOW(6),NOW(6))",
                UuidBinary.encode(shopVoucher),"S"+shopVoucher.toString().replace("-","").substring(0,20),UuidBinary.encode(shopA),UuidBinary.encode(buyer));
        db.update("UPDATE vouchers SET value=200000,min_order=? WHERE id=?",min,UuidBinary.encode(voucher));
        db.update("UPDATE vouchers SET value=60000 WHERE id=?",UuidBinary.encode(freeshop));
        var first=item("i1",shopA,500000);
        var second=item("i3",shopA,300000); second.put("tax_bps",500);
        snapshot.put("items",List.of(first,second,item("i2",shopB,400000)));
        snapshot.put("shops",List.of(m("shop_id",shopA.toString(),"fee",30000,"cod_enabled",true),
                m("shop_id",shopB.toString(),"fee",30000,"cod_enabled",true)));
        var platform=voucher(voucher,"PLATFORM","FIXED",200000); platform.put("min_order",min);
        snapshot.put("vouchers",List.of(platform,voucher(freeshop,"FREESHIP","FREESHIP",60000),
                m("id",shopVoucher.toString(),"code","SHOP","scope","SHOP","shop_id",shopA.toString(),
                        "type","FIXED","value",300000,"min_order",0,"max",null,"version",1)));
        var result=service.place(buyer,"golden",input,method,"token","req",null);
        UUID group=UUID.fromString((String)result.get("checkout_group_id"));
        var rows=(List<Map<String,Object>>)result.get("orders");
        UUID a=null,b=null;
        for(var row:rows) {
            if(shopA.toString().equals(row.get("shop_id"))) a=UUID.fromString((String)row.get("order_id"));
            else b=UUID.fromString((String)row.get("order_id"));
        }
        return new RecalcFixture(group,a,b,shopVoucher);
    }
    @SuppressWarnings("unchecked")
    @Test void recalculateGoldenAbsorptionReplayAndOutOfOrder() {
        var f=golden(900000);
        var body=new VoucherRecalculateController.Body(List.of(f.b()),List.of(new VoucherRecalculateController.Remaining(f.a(),false)));
        var result=recalculate.recalculate(f.group(),"cancel-b",body);
        var orders=(List<Map<String,Object>>)result.get("orders");
        assertEquals(1,orders.size());
        var order=orders.getFirst();
        assertEquals(111111L,order.get("absorbed_amount"));
        assertEquals(388889L,((Map<?,?>)order.get("amounts")).get("grand_total"));
        assertEquals(2,((List<?>)order.get("items")).size());
        long tax=((List<Map<String,Object>>)order.get("items")).stream().mapToLong(i->((Number)i.get("tax_amount")).longValue()).sum();
        assertEquals(((Number)((Map<?,?>)order.get("amounts")).get("tax")).longValue(),tax);
        var json=new tools.jackson.databind.ObjectMapper();
        assertEquals(json.readTree(json.writeValueAsString(result)),json.readTree(json.writeValueAsString(recalculate.recalculate(f.group(),"cancel-b",body))));
        var conflict=new VoucherRecalculateController.Body(List.of(f.a()),List.of(new VoucherRecalculateController.Remaining(f.b(),true)));
        assertEquals("CHECKOUT_IDEMPOTENCY_CONFLICT",assertThrows(CheckoutException.class,()->recalculate.recalculate(f.group(),"cancel-b",conflict)).code());
        var all=new VoucherRecalculateController.Body(List.of(f.a()),List.of(new VoucherRecalculateController.Remaining(f.b(),true)));
        var finalResult=recalculate.recalculate(f.group(),"cancel-a",all);
        assertEquals(List.of(),finalResult.get("orders"));
        assertEquals(0,db.queryForObject("SELECT SUM(used_count) FROM vouchers WHERE id IN (?,?,?)",Integer.class,
                UuidBinary.encode(voucher),UuidBinary.encode(freeshop),UuidBinary.encode(f.shopVoucher())));
        var stale=recalculate.recalculate(f.group(),"old-new-key",body);
        assertEquals(List.of(),stale.get("orders"));
    }
    @Test void capturedVnpayUsesOriginalSnapshotAfterVoucherEdit() {
        var f=golden(900000,"VNPAY");
        db.update("UPDATE vouchers SET min_order=0,version=version+1 WHERE id=?",UuidBinary.encode(voucher));
        var result=recalculate.recalculate(f.group(),"cancel-vnpay",new VoucherRecalculateController.Body(List.of(f.b()),
                List.of(new VoucherRecalculateController.Remaining(f.a(),true))));
        var order=(Map<?,?>)((List<?>)result.get("orders")).getFirst();
        assertEquals(111111L,order.get("absorbed_amount"));
        assertEquals(388889L,((Map<?,?>)order.get("amounts")).get("grand_total"));
    }
    @Test void remainingEligibleAndShopVoucherReleased() {
        var f=golden(0);
        var result=recalculate.recalculate(f.group(),"cancel-a",new VoucherRecalculateController.Body(List.of(f.a()),
                List.of(new VoucherRecalculateController.Remaining(f.b(),true))));
        assertEquals("RELEASED",db.queryForObject("SELECT status FROM voucher_redemptions WHERE checkout_group_id=? AND voucher_id=?",
                String.class,UuidBinary.encode(f.group()),UuidBinary.encode(f.shopVoucher())));
        assertEquals(0L,((Map<?,?>)((List<?>)result.get("orders")).getFirst()).get("absorbed_amount"));
    }

    @SuppressWarnings("unchecked")
    private Map<UUID,UUID> placeFreeshipGroup(String key,List<Map<String,Object>> items,List<Map<String,Object>> shops,
                                              long freeshipValue,long freeshipMin,long platformValue,long platformMin,
                                              UUID shopVoucherShop,long shopVoucherValue) {
        db.update("UPDATE vouchers SET value=?,min_order=? WHERE id=?",freeshipValue,freeshipMin,UuidBinary.encode(freeshop));
        var vouchersList=new ArrayList<Map<String,Object>>();
        var fs=voucher(freeshop,"FREESHIP","FREESHIP",freeshipValue); fs.put("min_order",freeshipMin);
        vouchersList.add(fs);
        if(platformValue>0) {
            db.update("UPDATE vouchers SET value=?,min_order=? WHERE id=?",platformValue,platformMin,UuidBinary.encode(voucher));
            var pl=voucher(voucher,"PLATFORM","FIXED",platformValue); pl.put("min_order",platformMin);
            vouchersList.add(pl);
        }
        if(shopVoucherShop!=null) {
            UUID shopVoucher=id();
            db.update("INSERT INTO vouchers (id,code,scope,shop_id,discount_type,value,min_order,starts_at,expires_at,status,created_by,version,created_at,updated_at) VALUES (?,?,'SHOP',?,'FIXED',?,0,DATE_SUB(NOW(6),INTERVAL 1 DAY),DATE_ADD(NOW(6),INTERVAL 1 DAY),'ACTIVE',?,1,NOW(6),NOW(6))",
                    UuidBinary.encode(shopVoucher),"S"+shopVoucher.toString().replace("-","").substring(0,20),
                    UuidBinary.encode(shopVoucherShop),shopVoucherValue,UuidBinary.encode(buyer));
            vouchersList.add(m("id",shopVoucher.toString(),"code","SHOP","scope","SHOP","shop_id",shopVoucherShop.toString(),
                    "type","FIXED","value",shopVoucherValue,"min_order",0,"max",null,"version",1));
        }
        snapshot.put("items",items);
        snapshot.put("shops",shops);
        snapshot.put("vouchers",vouchersList);
        var result=service.place(buyer,key,input,"COD","token","req",null);
        UUID group=UUID.fromString((String)result.get("checkout_group_id"));
        Map<UUID,UUID> orderByShop=new HashMap<>();
        for(var row:(List<Map<String,Object>>)result.get("orders"))
            orderByShop.put(UUID.fromString((String)row.get("shop_id")),UUID.fromString((String)row.get("order_id")));
        orderByShop.put(null,group);
        return orderByShop;
    }

    @SuppressWarnings("unchecked")
    @Test void recalculateFreeshipEligibleByRemainingSubtotalEvenWhenShippingBelowMinOrder() {
        // Shop A: subtotal 300k, ship 25k; Shop B: subtotal 200k, ship 25k; FREESHIP min_order 250k, value 50k.
        // Cancel Shop B -> remaining Shop A has subtotal 300k >= 250k, ship 25k < 250k -> NOT absorbed.
        var placed=placeFreeshipGroup("fs-eligible",
                List.of(item("i1",shopA,300_000),item("i2",shopB,200_000)),
                List.of(m("shop_id",shopA.toString(),"fee",25_000,"cod_enabled",true),
                        m("shop_id",shopB.toString(),"fee",25_000,"cod_enabled",true)),
                50_000,250_000,0,0,null,0);
        UUID group=placed.get(null), orderA=placed.get(shopA), orderB=placed.get(shopB);

        var res=recalculate.recalculate(group,"cancel-b-fs-ok",new VoucherRecalculateController.Body(
                List.of(orderB),List.of(new VoucherRecalculateController.Remaining(orderA,false))));
        var order=(Map<String,Object>)((List<?>)res.get("orders")).getFirst();
        assertEquals(0L,order.get("absorbed_amount"));
        assertEquals("NONE",order.get("adjustment"));
        assertEquals(25_000L,((Map<?,?>)order.get("amounts")).get("freeship_discount"));
        assertEquals(300_000L,((Map<?,?>)order.get("amounts")).get("grand_total"));
        assertEquals(25_000L,db.queryForObject("SELECT discount_amount FROM voucher_redemptions WHERE checkout_group_id=? AND voucher_id=?",
                Long.class,UuidBinary.encode(group),UuidBinary.encode(freeshop)));
        assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM voucher_adjustments WHERE checkout_group_id=? AND type='VOUCHER_ADJUSTMENT_ABSORBED'",
                Integer.class,UuidBinary.encode(group)));
    }

    @SuppressWarnings("unchecked")
    @Test void recalculateFreeshipAbsorbedByRemainingSubtotalEvenWhenShippingAboveMinOrder() {
        // Shop A: subtotal 150k, ship 250k; Shop B: subtotal 200k, ship 50k; FREESHIP min_order 200k, value 300k.
        // Before cancel: subtotal 350k >= 200k. Cancel Shop B -> remaining subtotal 150k < 200k even though ship 250k > 200k -> ABSORBED 250k.
        var placed=placeFreeshipGroup("fs-absorbed-high-ship",
                List.of(item("i1",shopA,150_000),item("i2",shopB,200_000)),
                List.of(m("shop_id",shopA.toString(),"fee",250_000,"cod_enabled",true),
                        m("shop_id",shopB.toString(),"fee",50_000,"cod_enabled",true)),
                300_000,200_000,0,0,null,0);
        UUID group=placed.get(null), orderA=placed.get(shopA), orderB=placed.get(shopB);

        var res=recalculate.recalculate(group,"cancel-b-fs-abs",new VoucherRecalculateController.Body(
                List.of(orderB),List.of(new VoucherRecalculateController.Remaining(orderA,false))));
        var order=(Map<String,Object>)((List<?>)res.get("orders")).getFirst();
        assertEquals(250_000L,order.get("absorbed_amount"));
        assertEquals("VOUCHER_ADJUSTMENT_ABSORBED",order.get("adjustment"));
        assertEquals(250_000L,((Map<?,?>)order.get("amounts")).get("freeship_discount"));
        assertEquals(150_000L,((Map<?,?>)order.get("amounts")).get("grand_total"));
        assertEquals(250_000L,db.queryForObject("SELECT discount_amount FROM voucher_redemptions WHERE checkout_group_id=? AND voucher_id=?",
                Long.class,UuidBinary.encode(group),UuidBinary.encode(freeshop)));
        assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM voucher_adjustments WHERE checkout_group_id=? AND order_id=? AND voucher_id=? AND type='VOUCHER_ADJUSTMENT_ABSORBED' AND absorbed_amount=250000",
                Integer.class,UuidBinary.encode(group),UuidBinary.encode(orderA),UuidBinary.encode(freeshop)));
    }

    @SuppressWarnings("unchecked")
    @Test void recalculateFreeshipRemainingShippingZeroReleasesVoucherWithoutAbsorption() {
        // Remaining order has shipping_fee = 0 and subtotal >= min_order -> freeship released, absorbed_amount = 0.
        var zeroShip=placeFreeshipGroup("fs-zero-ship",
                List.of(item("i1",shopA,250_000),item("i2",shopB,150_000)),
                List.of(m("shop_id",shopA.toString(),"fee",0,"cod_enabled",true),
                        m("shop_id",shopB.toString(),"fee",30_000,"cod_enabled",true)),
                30_000,200_000,0,0,null,0);
        UUID zGroup=zeroShip.get(null), zOrderA=zeroShip.get(shopA), zOrderB=zeroShip.get(shopB);
        var zRes=recalculate.recalculate(zGroup,"cancel-b-zero-ship",new VoucherRecalculateController.Body(
                List.of(zOrderB),List.of(new VoucherRecalculateController.Remaining(zOrderA,false))));
        var zOrder=(Map<String,Object>)((List<?>)zRes.get("orders")).getFirst();
        assertEquals(0L,zOrder.get("absorbed_amount"));
        assertEquals("NONE",zOrder.get("adjustment"));
        assertEquals(0L,((Map<?,?>)zOrder.get("amounts")).get("shipping_fee"));
        assertEquals(0L,((Map<?,?>)zOrder.get("amounts")).get("freeship_discount"));
        assertEquals("RELEASED",db.queryForObject("SELECT status FROM voucher_redemptions WHERE checkout_group_id=? AND voucher_id=?",
                String.class,UuidBinary.encode(zGroup),UuidBinary.encode(freeshop)));
    }

    @SuppressWarnings("unchecked")
    @Test void recalculateFreeshipThreeShopsWithZeroShippingOrderUsesCombinedSubtotal() {
        // 3 shops where remaining includes a 0-shipping order + a 20k-shipping order,
        // combined subtotal (400k) meets FREESHIP min_order (350k) even though remaining shipping (20k) is well below min_order.
        UUID shopC=id();
        var threeShop=placeFreeshipGroup("fs-three-zero-ship",
                List.of(item("i1",shopA,300_000),item("i2",shopB,100_000),item("i3",shopC,100_000)),
                List.of(m("shop_id",shopA.toString(),"fee",0,"cod_enabled",true),
                        m("shop_id",shopB.toString(),"fee",20_000,"cod_enabled",true),
                        m("shop_id",shopC.toString(),"fee",20_000,"cod_enabled",true)),
                40_000,350_000,0,0,null,0);
        UUID tGroup=threeShop.get(null), tOrderA=threeShop.get(shopA), tOrderB=threeShop.get(shopB), tOrderC=threeShop.get(shopC);
        var tRes=recalculate.recalculate(tGroup,"cancel-c-zero-ship",new VoucherRecalculateController.Body(
                List.of(tOrderC),List.of(new VoucherRecalculateController.Remaining(tOrderA,false),
                        new VoucherRecalculateController.Remaining(tOrderB,false))));
        for(var o:(List<Map<String,Object>>)tRes.get("orders")) {
            assertEquals(0L,o.get("absorbed_amount"));
            assertEquals("NONE",o.get("adjustment"));
        }
    }

    @SuppressWarnings("unchecked")
    @Test void recalculateShopAndPlatformUsePostShopGoodsWhileFreeshipUsesGrossSubtotal() {
        // Remaining Shop A: subtotal 300k, shop_discount 100k -> goods 200k < platform min_order 250k (PLATFORM absorbed),
        // while gross subtotal 300k >= freeship min_order 250k (FREESHIP NOT absorbed).
        var mixed=placeFreeshipGroup("fs-vs-platform-shop",
                List.of(item("i1",shopA,300_000),item("i2",shopB,200_000)),
                List.of(m("shop_id",shopA.toString(),"fee",20_000,"cod_enabled",true),
                        m("shop_id",shopB.toString(),"fee",20_000,"cod_enabled",true)),
                40_000,250_000,40_000,250_000,shopA,100_000);
        UUID mGroup=mixed.get(null), mOrderA=mixed.get(shopA), mOrderB=mixed.get(shopB);
        var mRes=recalculate.recalculate(mGroup,"cancel-b-mixed",new VoucherRecalculateController.Body(
                List.of(mOrderB),List.of(new VoucherRecalculateController.Remaining(mOrderA,false))));
        var mOrder=(Map<String,Object>)((List<?>)mRes.get("orders")).getFirst();
        assertEquals(20_000L,mOrder.get("absorbed_amount"));
        assertEquals("VOUCHER_ADJUSTMENT_ABSORBED",mOrder.get("adjustment"));
        assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM voucher_adjustments WHERE checkout_group_id=? AND order_id=? AND voucher_id=? AND type='VOUCHER_ADJUSTMENT_ABSORBED' AND absorbed_amount=20000",
                Integer.class,UuidBinary.encode(mGroup),UuidBinary.encode(mOrderA),UuidBinary.encode(voucher)));
        assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM voucher_adjustments WHERE checkout_group_id=? AND order_id=? AND voucher_id=? AND type='VOUCHER_ADJUSTMENT_ABSORBED'",
                Integer.class,UuidBinary.encode(mGroup),UuidBinary.encode(mOrderA),UuidBinary.encode(freeshop)));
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
    @Test void releaseDoneBlocksOrderCreateAndSkipsRedundantReleaseOnRecovery() {
        UUID r1=id();
        when(inventory.reserve(anyString(),any(),anyList(),anyString(),anyString(),isNull()))
                .thenReturn(m("reservation_id",r1.toString(),"status","RESERVED"))
                .thenThrow(new CheckoutException("CHECKOUT_STOCK_UNAVAILABLE",org.springframework.http.HttpStatus.CONFLICT,"Stock"));
        assertEquals("CHECKOUT_STOCK_UNAVAILABLE",assertThrows(CheckoutException.class,
                ()->service.place(buyer,"b302-done",input,"COD","token","req",null)).code());
        UUID group=store.find(buyer,"b302-done").orElseThrow().id();
        // Simulate failure persisting FAILED status after release-r1 already completed locally.
        db.update("UPDATE checkout_groups SET status='RECONCILING',recovery_until=NULL WHERE id=?",UuidBinary.encode(group));
        when(orders.abort(eq(group.toString()),anyString(),isNull())).thenReturn(m("status","ABORTED"));
        clearInvocations(inventory,orders);
        assertTrue(recovery.claim(group,"worker"));
        worker().recover(recovery.load(group,"worker"));
        assertEquals("FAILED",store.find(buyer,"b302-done").orElseThrow().status());
        assertEquals("CHECKOUT_STOCK_UNAVAILABLE",store.find(buyer,"b302-done").orElseThrow().failure());
        verify(inventory,never()).reserve(anyString(),any(),anyList(),anyString(),anyString(),isNull());
        verify(inventory,never()).release(eq(r1.toString()),anyString(),anyString(),isNull());
        verify(orders,never()).create(anyString(),anyMap(),anyString(),isNull());
    }
    @Test void remoteReleaseSucceededWithLocalStepPendingRecoversWithoutOrderCreate() {
        UUID r1=id();
        when(inventory.reserve(anyString(),any(),anyList(),anyString(),anyString(),isNull()))
                .thenReturn(m("reservation_id",r1.toString(),"status","RESERVED"))
                .thenThrow(new CheckoutException("CHECKOUT_STOCK_UNAVAILABLE",org.springframework.http.HttpStatus.CONFLICT,"Stock"));
        // Simulate remote release succeeding then network/local persistence failing so release-r1 stays PENDING.
        when(inventory.release(eq(r1.toString()),eq("CHECKOUT_FAILED"),anyString(),isNull()))
                .thenThrow(new RuntimeException("lost release response"))
                .thenReturn(m("reservation_id",r1.toString(),"status","EXPIRED"));
        assertEquals("CHECKOUT_IN_PROGRESS",assertThrows(CheckoutException.class,
                ()->service.place(buyer,"b302-pending",input,"COD","token","req",null)).code());
        UUID group=store.find(buyer,"b302-pending").orElseThrow().id();
        assertEquals("PENDING",db.queryForObject(
                "SELECT state FROM checkout_saga_steps WHERE checkout_group_id=? AND step_key=?",
                String.class,UuidBinary.encode(group),"release-"+r1));
        db.update("UPDATE checkout_groups SET recovery_until=NULL WHERE id=?",UuidBinary.encode(group));
        when(orders.abort(eq(group.toString()),anyString(),isNull())).thenReturn(m("status","ABORTED"));
        clearInvocations(inventory,orders);
        assertTrue(recovery.claim(group,"worker"));
        worker().recover(recovery.load(group,"worker"));
        assertEquals("FAILED",store.find(buyer,"b302-pending").orElseThrow().status());
        assertEquals("CHECKOUT_STOCK_UNAVAILABLE",store.find(buyer,"b302-pending").orElseThrow().failure());
        assertEquals("DONE",db.queryForObject(
                "SELECT state FROM checkout_saga_steps WHERE checkout_group_id=? AND step_key=?",
                String.class,UuidBinary.encode(group),"release-"+r1));
        verify(inventory,never()).reserve(anyString(),any(),anyList(),anyString(),anyString(),isNull());
        verify(inventory,times(1)).release(eq(r1.toString()),eq("CHECKOUT_FAILED"),anyString(),isNull());
        verify(orders,never()).create(anyString(),anyMap(),anyString(),isNull());
    }
    @Test void remoteReleaseTimeoutRemainsFailClosedAcrossRetries() {
        UUID r1=id();
        when(inventory.reserve(anyString(),any(),anyList(),anyString(),anyString(),isNull()))
                .thenReturn(m("reservation_id",r1.toString(),"status","RESERVED"))
                .thenThrow(new CheckoutException("CHECKOUT_STOCK_UNAVAILABLE",org.springframework.http.HttpStatus.CONFLICT,"Stock"));
        when(inventory.release(eq(r1.toString()),eq("CHECKOUT_FAILED"),anyString(),isNull()))
                .thenThrow(new CheckoutException("CHECKOUT_DEPENDENCY_UNAVAILABLE",org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE,"timeout"))
                .thenThrow(new CheckoutException("CHECKOUT_DEPENDENCY_UNAVAILABLE",org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE,"still timeout"))
                .thenReturn(m("reservation_id",r1.toString(),"status","RELEASED"));
        assertEquals("CHECKOUT_IN_PROGRESS",assertThrows(CheckoutException.class,
                ()->service.place(buyer,"b302-timeout",input,"VNPAY","token","req",null)).code());
        UUID group=store.find(buyer,"b302-timeout").orElseThrow().id();
        db.update("UPDATE checkout_groups SET recovery_until=NULL WHERE id=?",UuidBinary.encode(group));
        when(orders.abort(eq(group.toString()),anyString(),isNull())).thenReturn(m("status","ABORTED"));
        clearInvocations(inventory,orders);
        assertTrue(recovery.claim(group,"worker"));
        assertThrows(CheckoutException.class,()->worker().recover(recovery.load(group,"worker")));
        assertEquals("RECONCILING",store.find(buyer,"b302-timeout").orElseThrow().status());
        verify(orders,never()).create(anyString(),anyMap(),anyString(),isNull());
        verify(inventory,never()).reserve(anyString(),any(),anyList(),anyString(),anyString(),isNull());
        worker().recover(recovery.load(group,"worker"));
        assertEquals("FAILED",store.find(buyer,"b302-timeout").orElseThrow().status());
        verify(orders,never()).create(anyString(),anyMap(),anyString(),isNull());
        verify(inventory,times(2)).release(eq(r1.toString()),eq("CHECKOUT_FAILED"),anyString(),isNull());
    }
    @Test void releaseIntentAfterOrderAbortOnlyReleasesPendingAndNeverCreatesOrder() {
        UUID r1=id(),r2=id();
        when(inventory.reserve(anyString(),any(),anyList(),anyString(),anyString(),isNull()))
                .thenReturn(m("reservation_id",r1.toString(),"status","RESERVED"))
                .thenReturn(m("reservation_id",r2.toString(),"status","RESERVED"));
        doThrow(new UpstreamHttp.UpstreamFailure(400,"ORDER_INVALID_INPUT"))
                .when(orders).create(anyString(),anyMap(),anyString(),isNull());
        when(orders.abort(anyString(),anyString(),isNull())).thenReturn(m("status","ABORTED"));
        when(inventory.release(eq(r1.toString()),eq("CHECKOUT_FAILED"),anyString(),isNull()))
                .thenReturn(m("reservation_id",r1.toString(),"status","RELEASED"));
        when(inventory.release(eq(r2.toString()),eq("CHECKOUT_FAILED"),anyString(),isNull()))
                .thenThrow(new RuntimeException("r2 timeout"))
                .thenReturn(m("reservation_id",r2.toString(),"status","RELEASED"));
        assertEquals("CHECKOUT_IN_PROGRESS",assertThrows(CheckoutException.class,
                ()->service.place(buyer,"b302-abort",input,"COD","token","req",null)).code());
        UUID group=store.find(buyer,"b302-abort").orElseThrow().id();
        db.update("UPDATE checkout_groups SET recovery_until=NULL WHERE id=?",UuidBinary.encode(group));
        clearInvocations(inventory,orders);
        assertTrue(recovery.claim(group,"worker"));
        worker().recover(recovery.load(group,"worker"));
        assertEquals("FAILED",store.find(buyer,"b302-abort").orElseThrow().status());
        assertEquals("CHECKOUT_DEPENDENCY_UNAVAILABLE",store.find(buyer,"b302-abort").orElseThrow().failure());
        verify(inventory,never()).release(eq(r1.toString()),anyString(),anyString(),isNull());
        verify(inventory,times(1)).release(eq(r2.toString()),eq("CHECKOUT_FAILED"),anyString(),isNull());
        verify(orders,never()).create(anyString(),anyMap(),anyString(),isNull());
    }
    @Test void releaseIntentWithCreatedFenceFailsClosed() {
        UUID r1=id();
        when(inventory.reserve(anyString(),any(),anyList(),anyString(),anyString(),isNull()))
                .thenReturn(m("reservation_id",r1.toString(),"status","RESERVED"))
                .thenThrow(new CheckoutException("CHECKOUT_STOCK_UNAVAILABLE",org.springframework.http.HttpStatus.CONFLICT,"Stock"));
        when(inventory.release(eq(r1.toString()),eq("CHECKOUT_FAILED"),anyString(),isNull()))
                .thenThrow(new RuntimeException("ambiguous"));
        assertEquals("CHECKOUT_IN_PROGRESS",assertThrows(CheckoutException.class,
                ()->service.place(buyer,"b302-fence",input,"COD","token","req",null)).code());
        UUID group=store.find(buyer,"b302-fence").orElseThrow().id();
        db.update("UPDATE checkout_groups SET recovery_until=NULL WHERE id=?",UuidBinary.encode(group));
        when(orders.abort(eq(group.toString()),anyString(),isNull())).thenReturn(m("status","CREATED"));
        clearInvocations(orders);
        assertTrue(recovery.claim(group,"worker"));
        assertThrows(IllegalStateException.class,()->worker().recover(recovery.load(group,"worker")));
        verify(orders,never()).create(anyString(),anyMap(),anyString(),isNull());
    }
    @Test void recoveryDoesNotReleaseOtherCheckoutReservationAndReplaysSafely() {
        UUID buyerB=id(),rA=id(),rB1=id(),rB2=id();
        when(preview.verifyForPlace(eq(buyerB),eq(input),eq("token"),anyString(),isNull()))
                .thenReturn(new CheckoutPreviewService.Prepared(Map.of(),snapshot,null,false));
        when(inventory.reserve(anyString(),any(),anyList(),anyString(),anyString(),isNull()))
                .thenReturn(m("reservation_id",rB1.toString(),"status","RESERVED"))
                .thenReturn(m("reservation_id",rB2.toString(),"status","RESERVED"));
        var groupB=UUID.fromString((String)service.place(buyerB,"b302-other",input,"COD","token","req",null).get("checkout_group_id"));
        assertNotNull(groupB);
        when(inventory.reserve(anyString(),any(),anyList(),anyString(),anyString(),isNull()))
                .thenReturn(m("reservation_id",rA.toString(),"status","RESERVED"))
                .thenThrow(new CheckoutException("CHECKOUT_STOCK_UNAVAILABLE",org.springframework.http.HttpStatus.CONFLICT,"Stock"));
        when(inventory.release(eq(rA.toString()),eq("CHECKOUT_FAILED"),anyString(),isNull()))
                .thenThrow(new RuntimeException("lost"))
                .thenReturn(m("reservation_id",rA.toString(),"status","RELEASED"));
        assertEquals("CHECKOUT_IN_PROGRESS",assertThrows(CheckoutException.class,
                ()->service.place(buyer,"b302-a",input,"COD","token","req",null)).code());
        UUID groupA=store.find(buyer,"b302-a").orElseThrow().id();
        db.update("UPDATE checkout_groups SET recovery_until=NULL WHERE id=?",UuidBinary.encode(groupA));
        when(orders.abort(eq(groupA.toString()),anyString(),isNull())).thenReturn(m("status","ABORTED"));
        clearInvocations(inventory,orders);
        assertTrue(recovery.claim(groupA,"worker"));
        var loaded=recovery.load(groupA,"worker");
        worker().recover(loaded);
        assertFalse(recovery.claim(groupA,"worker-2"));
        assertThrows(IllegalStateException.class,()->worker().recover(loaded));
        assertEquals("CHECKOUT_STOCK_UNAVAILABLE",assertThrows(CheckoutException.class,
                ()->service.place(buyer,"b302-a",input,"COD","token","req",null)).code());
        verify(inventory,never()).release(eq(rB1.toString()),anyString(),anyString(),isNull());
        verify(inventory,never()).release(eq(rB2.toString()),anyString(),anyString(),isNull());
        verify(inventory,times(1)).release(eq(rA.toString()),eq("CHECKOUT_FAILED"),anyString(),isNull());
        verify(orders,never()).create(anyString(),anyMap(),anyString(),isNull());
        assertEquals("FAILED",store.find(buyer,"b302-a").orElseThrow().status());
        assertEquals("ORDERS_CREATED",store.find(buyerB,"b302-other").orElseThrow().status());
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
