package com.taca.checkout.preview;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.taca.checkout.integration.*;
import com.taca.checkout.platform.CheckoutException;
import com.taca.checkout.pricing.CheckoutCalculator;
import com.taca.checkout.voucher.PreviewVoucherReader;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class CheckoutPreviewServiceTest {
    final UUID buyer=UUID.randomUUID(),address=UUID.randomUUID(),shopA=UUID.randomUUID(),shopB=UUID.randomUUID();
    final String a=shopA.toString(),b=shopB.toString();
    final CartClient cart=mock(CartClient.class);
    final CatalogClient catalog=mock(CatalogClient.class);
    final AuthUserClient auth=mock(AuthUserClient.class);
    final InventoryClient inventory=mock(InventoryClient.class);
    final ShipmentClient shipment=mock(ShipmentClient.class);
    final PreviewVoucherReader vouchers=mock(PreviewVoucherReader.class);
    final QuoteTokenService tokens=new QuoteTokenService("v1",
            Base64.getEncoder().encodeToString("01234567890123456789012345678901".getBytes(StandardCharsets.UTF_8)),"","");
    final CheckoutPreviewService service=new CheckoutPreviewService(cart,catalog,auth,inventory,shipment,vouchers,tokens);
    CheckoutPreviewService.Request input;

    @BeforeEach void setup() {
        input=new CheckoutPreviewService.Request("cart",List.of("i1","i2"),address,List.of("voucher"));
        when(cart.read(buyer,"i1,i2","req",null)).thenReturn(new CartClient.Cart("cart",List.of(
                new CartClient.Item("i1","p1","s1",a,2,7,100000),
                new CartClient.Item("i2","p2","s2",b,1,3,400000))));
        when(auth.buyerAddress(buyer,address,"req",null)).thenReturn(new AuthUserClient.BuyerAddress(buyer,address,
                "buyer@example.com",Map.of("line1","Private","province","P","ward","W")));
        when(auth.pickup(any(),eq("req"),isNull())).thenAnswer(call->new AuthUserClient.Pickup(call.getArgument(0),true,Map.of("line1","Warehouse")));
        when(catalog.product("p1","s1",a,"req",null)).thenReturn(new CatalogClient.Product("p1","s1",a,"A","Item A","A",100000,1000,""));
        when(catalog.product("p2","s2",b,"req",null)).thenReturn(new CatalogClient.Product("p2","s2",b,"B","Item B","B",400000,500,""));
        when(inventory.availability(anyList(),eq("req"),isNull())).thenReturn(List.of(
                new InventoryClient.Availability("s1",10,"ACTIVE"),new InventoryClient.Availability("s2",10,"ACTIVE")));
        when(shipment.quoteDetails(anyString(),anyMap(),anyMap(),anyList(),eq("req"),isNull()))
                .thenReturn(new ShipmentClient.Quote(30000,1,3,Instant.now().plusSeconds(1800)));
        var voucher=new CheckoutCalculator.Voucher("voucher",CheckoutCalculator.Scope.PLATFORM,null,
                CheckoutCalculator.DiscountType.FIXED,100000,0,null);
        when(vouchers.read(buyer,List.of("voucher"))).thenReturn(new PreviewVoucherReader.Result(
                List.of(new PreviewVoucherReader.Entry(voucher,"SAVE",1)),List.of()));
    }

    @Test void twoShopsCalculateAndVerifyWithoutMutations() {
        var result=service.preview(buyer,input,"req",null);
        var summary=(Map<?,?>)result.get("summary");
        assertEquals(600000L,summary.get("subtotal"));
        assertEquals(60000L,summary.get("shipping_fee"));
        assertEquals(0L,summary.get("shop_discount"));
        assertEquals(100000L,summary.get("platform_discount"));
        assertEquals(0L,summary.get("freeship_discount"));
        assertEquals(100000L,summary.get("discount"));
        assertEquals(560000L,summary.get("grand_total"));
        assertEquals(2,((List<?>)result.get("shops")).size());
        assertEquals(Boolean.FALSE,result.get("blocked"));
        String token=(String)result.get("quote_token");
        assertNotNull(token);
        assertNotNull(result.get("expires_at"));
        assertFalse(service.verifyForPlace(buyer,input,token,"req",null).blocked());
        verify(inventory,never()).reserve(anyString(),any(),anyList(),anyString(),anyString(),nullable(String.class));
        verify(inventory,never()).release(anyString(),anyString(),anyString(),nullable(String.class));
        verify(cart,never()).checkedOut(any(),any(),anyString(),anyString(),nullable(String.class));
    }

    @Test void previewReturnsCodAvailabilityForEachShopAndBindsItToQuote() {
        when(auth.pickup(eq(shopB),eq("req"),isNull()))
                .thenReturn(new AuthUserClient.Pickup(shopB,false,Map.of("line1","Warehouse")));
        var result=service.preview(buyer,input,"req",null);
        var shops=(List<?>)result.get("shops");
        Map<String,Object> byId=new HashMap<>();
        for (var row:shops) {
            var shop=(Map<?,?>)row;
            byId.put((String)shop.get("shop_id"),shop.get("cod_enabled"));
        }
        assertEquals(Boolean.TRUE,byId.get(a));
        assertEquals(Boolean.FALSE,byId.get(b));
        String token=(String)result.get("quote_token");
        assertFalse(service.verifyForPlace(buyer,input,token,"req",null).blocked());
        when(auth.pickup(eq(shopB),eq("req"),isNull()))
                .thenReturn(new AuthUserClient.Pickup(shopB,true,Map.of("line1","Warehouse")));
        assertEquals("CHECKOUT_PRICE_CHANGED",assertThrows(CheckoutException.class,
                ()->service.verifyForPlace(buyer,input,token,"req",null)).code());
    }

    @Test void changedPriceAddressRevisionAndFeeInvalidateToken() {
        String token=(String)service.preview(buyer,input,"req",null).get("quote_token");
        when(catalog.product("p1","s1",a,"req",null)).thenReturn(new CatalogClient.Product("p1","s1",a,"A","Item A","A",110000,1000,""));
        assertEquals("CHECKOUT_PRICE_CHANGED",assertThrows(CheckoutException.class,
                ()->service.verifyForPlace(buyer,input,token,"req",null)).code());
        var updated=service.preview(buyer,input,"req",null);
        assertTrue(((List<?>)updated.get("warnings")).stream().anyMatch(w->"PRICE_CHANGED".equals(((Map<?,?>)w).get("code"))));
        String changed=(String)updated.get("quote_token");
        when(auth.buyerAddress(buyer,address,"req",null)).thenReturn(new AuthUserClient.BuyerAddress(buyer,address,"buyer@example.com",Map.of("line1","Changed")));
        assertThrows(CheckoutException.class,()->service.verifyForPlace(buyer,input,changed,"req",null));
        when(shipment.quoteDetails(anyString(),anyMap(),anyMap(),anyList(),eq("req"),isNull()))
                .thenReturn(new ShipmentClient.Quote(31000,1,3,Instant.now().plusSeconds(1800)));
        assertThrows(CheckoutException.class,()->service.verifyForPlace(buyer,input,changed,"req",null));
        when(cart.read(buyer,"i1,i2","req",null)).thenReturn(new CartClient.Cart("cart",List.of(
                new CartClient.Item("i1","p1","s1",a,2,8,100000),new CartClient.Item("i2","p2","s2",b,1,3,400000))));
        assertThrows(CheckoutException.class,()->service.verifyForPlace(buyer,input,changed,"req",null));
    }

    @Test void lowStockWarnsAndCannotPlace() {
        String validToken=(String)service.preview(buyer,input,"req",null).get("quote_token");
        when(inventory.availability(anyList(),eq("req"),isNull())).thenReturn(List.of(
                new InventoryClient.Availability("s1",1,"ACTIVE"),new InventoryClient.Availability("s2",10,"ACTIVE")));
        var result=service.preview(buyer,input,"req",null);
        assertTrue(((List<?>)result.get("warnings")).stream().anyMatch(w->"STOCK_LOW".equals(((Map<?,?>)w).get("code"))));
        assertFalse(result.containsKey("quote_token"));
        assertFalse(result.containsKey("expires_at"));
        assertThrows(CheckoutException.class,()->service.verifyForPlace(buyer,input,validToken,"req",null));
    }

    @Test void unavailableProductReturnsWarningWithoutQuote() {
        when(catalog.product("p2","s2",b,"req",null)).thenThrow(new CheckoutException(
                "CHECKOUT_PRODUCT_UNAVAILABLE",org.springframework.http.HttpStatus.CONFLICT,"Product unavailable"));
        var result=service.preview(buyer,input,"req",null);
        assertTrue(((List<?>)result.get("warnings")).stream().anyMatch(w->"ITEM_UNAVAILABLE".equals(((Map<?,?>)w).get("code"))));
        assertEquals(Boolean.TRUE,result.get("blocked"));
        assertFalse(result.containsKey("quote_token"));
        assertFalse(result.containsKey("expires_at"));
    }

    @Test void allItemsUnavailableReturnsBlockedTrueEmptyShopsAndNoQuoteToken() {
        when(catalog.product("p1","s1",a,"req",null)).thenThrow(new CheckoutException(
                "CHECKOUT_PRODUCT_UNAVAILABLE",org.springframework.http.HttpStatus.CONFLICT,"Product unavailable"));
        when(catalog.product("p2","s2",b,"req",null)).thenThrow(new CheckoutException(
                "CHECKOUT_PRODUCT_UNAVAILABLE",org.springframework.http.HttpStatus.CONFLICT,"Product unavailable"));
        var result=service.preview(buyer,input,"req",null);
        assertEquals(Boolean.TRUE,result.get("blocked"));
        assertTrue(((List<?>)result.get("shops")).isEmpty());
        assertFalse(result.containsKey("quote_token"));
        assertFalse(result.containsKey("expires_at"));
        @SuppressWarnings("unchecked") var warnings=(List<Map<String,Object>>)result.get("warnings");
        assertTrue(warnings.stream().anyMatch(w->"ITEM_UNAVAILABLE".equals(w.get("code")) && "i1".equals(w.get("item_id"))));
        assertTrue(warnings.stream().anyMatch(w->"ITEM_UNAVAILABLE".equals(w.get("code")) && "i2".equals(w.get("item_id"))));
    }

    @Test void shopWarehouseMissingEmitsDistinctWarningAndBlocksQuote() {
        when(auth.pickup(eq(shopA),eq("req"),isNull())).thenThrow(new CheckoutException(
                "CHECKOUT_SHOP_WAREHOUSE_MISSING",org.springframework.http.HttpStatus.CONFLICT,"Shop warehouse missing"));
        var result=service.preview(buyer,input,"req",null);
        assertEquals(Boolean.TRUE,result.get("blocked"));
        assertFalse(result.containsKey("quote_token"));
        assertFalse(result.containsKey("expires_at"));
        @SuppressWarnings("unchecked") var warnings=(List<Map<String,Object>>)result.get("warnings");
        assertTrue(warnings.stream().anyMatch(w->"SHOP_WAREHOUSE_MISSING".equals(w.get("code"))
                && a.equals(w.get("shop_id")) && "i1".equals(w.get("item_id"))));
        assertFalse(warnings.stream().anyMatch(w->"ITEM_UNAVAILABLE".equals(w.get("code"))));
        @SuppressWarnings("unchecked") var shops=(List<Map<String,Object>>)result.get("shops");
        assertEquals(1,shops.size());
        assertEquals(b,shops.getFirst().get("shop_id"));
    }

    @Test void placeRejectsEmptyCartBeforeOtherDependencies() {
        when(cart.read(buyer,"i1,i2","req",null)).thenReturn(new CartClient.Cart("cart",List.of()));
        assertEquals("CHECKOUT_CART_EMPTY",assertThrows(CheckoutException.class,
                ()->service.verifyForPlace(buyer,input,"expired","req",null)).code());
        verifyNoInteractions(auth,catalog,inventory,shipment,vouchers);
    }

    @Test void ownershipAndDependencyErrorsStopPreview() {
        when(auth.buyerAddress(buyer,address,"req",null)).thenThrow(new CheckoutException("CHECKOUT_ADDRESS_INVALID",
                org.springframework.http.HttpStatus.BAD_REQUEST,"Address unavailable"));
        assertEquals("CHECKOUT_ADDRESS_INVALID",assertThrows(CheckoutException.class,()->service.preview(buyer,input,"req",null)).code());
        verifyNoInteractions(catalog,inventory,shipment,vouchers);
    }
    @Test void rejectsAmbiguousOrDuplicateSelectionsBeforeCallingUpstreams() {
        for (var ids:List.of(List.of("i1,i2"),List.of("i1","i1"),List.of(""))) {
            var invalid=new CheckoutPreviewService.Request("cart",ids,address,List.of());
            assertEquals("CHECKOUT_INVALID_INPUT",assertThrows(CheckoutException.class,
                    ()->service.preview(buyer,invalid,"req",null)).code());
        }
        verifyNoInteractions(cart,catalog,auth,inventory,shipment,vouchers);
    }

    @Test void previewFreeshipEligibilityUsesSubtotalNotShippingFee() {
        var fsInput=new CheckoutPreviewService.Request("cart",List.of("i1","i2"),address,List.of("fs"));

        // subtotal = 600_000 >= min_order 500_000, shipBase = 60_000 < min_order 500_000 -> eligible
        var eligible=new CheckoutCalculator.Voucher("fs",CheckoutCalculator.Scope.FREESHIP,null,
                CheckoutCalculator.DiscountType.FREESHIP,40_000,500_000,null);
        when(vouchers.read(buyer,List.of("fs"))).thenReturn(new PreviewVoucherReader.Result(
                List.of(new PreviewVoucherReader.Entry(eligible,"FS500",1)),List.of()));
        var okPreview=service.preview(buyer,fsInput,"req",null);
        var okSummary=(Map<?,?>)okPreview.get("summary");
        assertEquals(600_000L,okSummary.get("subtotal"));
        assertEquals(60_000L,okSummary.get("shipping_fee"));
        assertEquals(40_000L,okSummary.get("freeship_discount"));
        assertEquals(620_000L,okSummary.get("grand_total"));
        assertTrue(((List<?>)okPreview.get("warnings")).isEmpty());
        assertNotNull(okPreview.get("quote_token"));

        // subtotal = 600_000 < min_order 700_000, even when shipBase = 800_000 > min_order -> ineligible
        var ineligible=new CheckoutCalculator.Voucher("fs",CheckoutCalculator.Scope.FREESHIP,null,
                CheckoutCalculator.DiscountType.FREESHIP,40_000,700_000,null);
        when(shipment.quoteDetails(anyString(),anyMap(),anyMap(),anyList(),eq("req"),isNull()))
                .thenReturn(new ShipmentClient.Quote(400_000,1,3,Instant.now().plusSeconds(1800)));
        when(vouchers.read(buyer,List.of("fs"))).thenReturn(new PreviewVoucherReader.Result(
                List.of(new PreviewVoucherReader.Entry(ineligible,"FS700",1)),List.of()));
        var failPreview=service.preview(buyer,fsInput,"req",null);
        var failSummary=(Map<?,?>)failPreview.get("summary");
        assertEquals(0L,failSummary.get("freeship_discount"));
        assertEquals(1_400_000L,failSummary.get("grand_total"));
        assertTrue(((List<?>)failPreview.get("warnings")).stream().anyMatch(w->
                "VOUCHER_NOT_APPLICABLE".equals(((Map<?,?>)w).get("code"))
                        && "fs".equals(((Map<?,?>)w).get("voucher_id"))
                        && "FS700".equals(((Map<?,?>)w).get("voucher_code"))));

        // subtotal = 600_000 >= min_order 500_000, shippingFee == 0 -> eligible (no warning), discount is 0
        when(shipment.quoteDetails(anyString(),anyMap(),anyMap(),anyList(),eq("req"),isNull()))
                .thenReturn(new ShipmentClient.Quote(0,1,3,Instant.now().plusSeconds(1800)));
        when(vouchers.read(buyer,List.of("fs"))).thenReturn(new PreviewVoucherReader.Result(
                List.of(new PreviewVoucherReader.Entry(eligible,"FS500",1)),List.of()));
        var zeroShipPreview=service.preview(buyer,fsInput,"req",null);
        var zeroShipSummary=(Map<?,?>)zeroShipPreview.get("summary");
        assertEquals(0L,zeroShipSummary.get("shipping_fee"));
        assertEquals(0L,zeroShipSummary.get("freeship_discount"));
        assertEquals(600_000L,zeroShipSummary.get("grand_total"));
        assertTrue(((List<?>)zeroShipPreview.get("warnings")).isEmpty());
    }

    @Test void multiSubOrderPreviewAndPlanPreserveIndependentPerShopShippingAndFreeshipInvariants() {
        UUID shopC=UUID.randomUUID();
        String c=shopC.toString();
        String fsId=UUID.randomUUID().toString();
        var multiInput=new CheckoutPreviewService.Request("cart",List.of("i1","i1b","i2","i3"),address,List.of(fsId));

        when(cart.read(buyer,"i1,i1b,i2,i3","req",null)).thenReturn(new CartClient.Cart("cart",List.of(
                new CartClient.Item("i1","p1","s1",a,1,1,300_000),
                new CartClient.Item("i1b","p1b","s1b",a,1,1,200_000),
                new CartClient.Item("i2","p2","s2",b,1,1,300_000),
                new CartClient.Item("i3","p3","s3",c,1,1,200_000))));
        when(catalog.product("p1","s1",a,"req",null)).thenReturn(new CatalogClient.Product("p1","s1",a,"Shop A","A1","A1",300_000,0,""));
        when(catalog.product("p1b","s1b",a,"req",null)).thenReturn(new CatalogClient.Product("p1b","s1b",a,"Shop A","A2","A2",200_000,0,""));
        when(catalog.product("p2","s2",b,"req",null)).thenReturn(new CatalogClient.Product("p2","s2",b,"Shop B","B1","B1",300_000,0,""));
        when(catalog.product("p3","s3",c,"req",null)).thenReturn(new CatalogClient.Product("p3","s3",c,"Shop C","C1","C1",200_000,0,""));
        when(inventory.availability(anyList(),eq("req"),isNull())).thenReturn(List.of(
                new InventoryClient.Availability("s1",5,"ACTIVE"),
                new InventoryClient.Availability("s1b",5,"ACTIVE"),
                new InventoryClient.Availability("s2",5,"ACTIVE"),
                new InventoryClient.Availability("s3",5,"ACTIVE")));
        when(shipment.carrier()).thenReturn("MOCK");
        when(shipment.quoteDetails(eq(a),anyMap(),anyMap(),anyList(),eq("req"),isNull()))
                .thenReturn(new ShipmentClient.Quote(25_000,1,2,Instant.now().plusSeconds(1800)));
        when(shipment.quoteDetails(eq(b),anyMap(),anyMap(),anyList(),eq("req"),isNull()))
                .thenReturn(new ShipmentClient.Quote(0,1,3,Instant.now().plusSeconds(1800)));
        when(shipment.quoteDetails(eq(c),anyMap(),anyMap(),anyList(),eq("req"),isNull()))
                .thenReturn(new ShipmentClient.Quote(30_000,2,4,Instant.now().plusSeconds(1800)));

        var freeship=new CheckoutCalculator.Voucher(fsId,CheckoutCalculator.Scope.FREESHIP,null,
                CheckoutCalculator.DiscountType.FREESHIP,22_000,500_000,null);
        when(vouchers.read(buyer,List.of(fsId))).thenReturn(new PreviewVoucherReader.Result(
                List.of(new PreviewVoucherReader.Entry(freeship,"FS22K",1)),List.of()));

        var result=service.preview(buyer,multiInput,"req",null);
        @SuppressWarnings("unchecked")
        var shops=(List<Map<String,Object>>)result.get("shops");
        @SuppressWarnings("unchecked")
        var summary=(Map<String,Object>)result.get("summary");

        // Shop A's 2 items grouped into 1 shop order -> 3 shops total, 1 quote call per shop
        assertEquals(3,shops.size());
        verify(shipment,times(1)).quoteDetails(eq(a),anyMap(),anyMap(),anyList(),eq("req"),isNull());
        verify(shipment,times(1)).quoteDetails(eq(b),anyMap(),anyMap(),anyList(),eq("req"),isNull());
        verify(shipment,times(1)).quoteDetails(eq(c),anyMap(),anyMap(),anyList(),eq("req"),isNull());

        Map<String,Map<String,Object>> byShop=new HashMap<>();
        for (var s:shops) byShop.put((String)s.get("shop_id"),s);

        assertEquals(25_000L,byShop.get(a).get("gross_shipping_fee"));
        assertEquals(0L,byShop.get(b).get("gross_shipping_fee"));
        assertEquals(0L,byShop.get(b).get("freeship_discount"));
        assertEquals(0L,byShop.get(b).get("net_shipping_fee"));
        assertEquals(30_000L,byShop.get(c).get("gross_shipping_fee"));
        assertEquals("MOCK",byShop.get(a).get("carrier"));
        assertNotNull(byShop.get(a).get("estimate"));
        assertEquals(byShop.get(a).get("shop_total"),byShop.get(a).get("grand_total"));

        long sumGross=shops.stream().mapToLong(s->((Number)s.get("gross_shipping_fee")).longValue()).sum();
        long sumNet=shops.stream().mapToLong(s->((Number)s.get("net_shipping_fee")).longValue()).sum();
        long sumTotal=shops.stream().mapToLong(s->((Number)s.get("shop_total")).longValue()).sum();
        assertEquals(55_000L,sumGross);
        assertEquals(sumGross,summary.get("shipping_fee"));
        assertEquals(sumGross,summary.get("gross_shipping_fee"));
        assertEquals(33_000L,sumNet);
        assertEquals(sumNet,summary.get("net_shipping_fee"));
        assertEquals(sumNet,summary.get("total_shipping_fee"));
        assertEquals(1_033_000L,sumTotal);
        assertEquals(sumTotal,summary.get("grand_total"));
        long sumGoodsDiscount=shops.stream().mapToLong(s->((Number)s.get("goods_discount")).longValue()).sum();
        long sumTotalDiscount=shops.stream().mapToLong(s->((Number)s.get("total_discount")).longValue()).sum();
        assertEquals(0L,sumGoodsDiscount);
        assertEquals(sumGoodsDiscount,summary.get("goods_discount"));
        assertEquals(22_000L,sumTotalDiscount);
        assertEquals(sumTotalDiscount,summary.get("total_discount"));
        assertEquals(sumTotalDiscount,summary.get("discount"));

        // Verify CheckoutPlan -> order-service payload matches preview invariants exactly
        String token=(String)result.get("quote_token");
        var prepared=service.verifyForPlace(buyer,multiInput,token,"req",null);
        var plan=com.taca.checkout.saga.CheckoutPlan.from(buyer,"VNPAY",prepared);
        assertEquals(3,plan.children().size());
        long planNetShip=plan.children().stream().mapToLong(ch->ch.amount().shippingFee()-ch.amount().freeshipDiscount()).sum();
        long planGrandTotal=plan.children().stream().mapToLong(ch->ch.amount().grandTotal()).sum();
        long planGoodsDiscount=plan.children().stream().mapToLong(ch->ch.amount().discount()).sum();
        assertEquals(sumNet,planNetShip);
        assertEquals(sumTotal,planGrandTotal);
        assertEquals(sumGoodsDiscount,planGoodsDiscount);
    }

    @Test void shippingDimensionsPropagateToQuoteTokenAndOrderPlan() {
        var dimInput=new CheckoutPreviewService.Request("cart",List.of("i1","i2"),address,List.of());
        when(vouchers.read(buyer,List.of())).thenReturn(new PreviewVoucherReader.Result(List.of(),List.of()));
        when(catalog.product("p1","s1",a,"req",null)).thenReturn(
                new CatalogClient.Product("p1","s1",a,"A","Item A","A",100000,1000,"",600,250,200,120));
        when(catalog.product("p2","s2",b,"req",null)).thenReturn(
                new CatalogClient.Product("p2","s2",b,"B","Item B","B",400000,500,"",0,null,null,null));

        var preview=service.preview(buyer,dimInput,"req",null);
        String token=(String)preview.get("quote_token");
        @SuppressWarnings("unchecked")
        var itemsCaptor=org.mockito.ArgumentCaptor.forClass(List.class);
        verify(shipment).quoteDetails(eq(a),anyMap(),anyMap(),itemsCaptor.capture(),eq("req"),isNull());
        @SuppressWarnings("unchecked")
        Map<String,Object> quotedA=((List<Map<String,Object>>)itemsCaptor.getValue()).getFirst();
        assertEquals(600,quotedA.get("weight_gram"));
        assertEquals(250,quotedA.get("length_mm"));
        assertEquals(200,quotedA.get("width_mm"));
        assertEquals(120,quotedA.get("height_mm"));

        var prepared=service.verifyForPlace(buyer,dimInput,token,"req",null);
        var plan=com.taca.checkout.saga.CheckoutPlan.from(buyer,"VNPAY",prepared);
        var childA=plan.children().stream().filter(c->a.equals(c.shopId())).findFirst().orElseThrow();
        var childB=plan.children().stream().filter(c->b.equals(c.shopId())).findFirst().orElseThrow();
        assertEquals(600,childA.items().getFirst().get("weight_gram"));
        assertEquals(250,childA.items().getFirst().get("length_mm"));
        assertEquals(0,childB.items().getFirst().get("weight_gram"));
        assertFalse(childB.items().getFirst().containsKey("length_mm"));

        // Changing product weight after preview invalidates quote_token before place
        when(catalog.product("p1","s1",a,"req",null)).thenReturn(
                new CatalogClient.Product("p1","s1",a,"A","Item A","A",100000,1000,"",900,250,200,120));
        assertEquals("CHECKOUT_PRICE_CHANGED",assertThrows(CheckoutException.class,
                ()->service.verifyForPlace(buyer,dimInput,token,"req",null)).code());
    }

    @Test void missingParcelDataBlocksOnlyAffectedShopWithoutMaskingValidShopOrGuessingSkus() {
        var dimInput=new CheckoutPreviewService.Request("cart",List.of("i1","i2"),address,List.of());
        when(vouchers.read(buyer,List.of())).thenReturn(new PreviewVoucherReader.Result(List.of(),List.of()));
        when(shipment.quoteDetails(eq(a),anyMap(),anyMap(),anyList(),eq("req"),isNull()))
                .thenThrow(new CheckoutException("CHECKOUT_PARCEL_DATA_MISSING",
                        org.springframework.http.HttpStatus.CONFLICT,
                        "Parcel data missing",
                        Map.of("unavailable_reason","PARCEL_DATA_MISSING","missing_sku_ids",List.of("s1"))));
        when(shipment.quoteDetails(eq(b),anyMap(),anyMap(),anyList(),eq("req"),isNull()))
                .thenReturn(new ShipmentClient.Quote(25_000,1,3,Instant.now().plusSeconds(1800)));

        var preview=service.preview(buyer,dimInput,"req",null);
        @SuppressWarnings("unchecked") var shops=(List<Map<String,Object>>)preview.get("shops");
        @SuppressWarnings("unchecked") var warnings=(List<Map<String,Object>>)preview.get("warnings");
        assertEquals(1,shops.size());
        assertEquals(b,shops.getFirst().get("shop_id"));
        assertFalse(preview.containsKey("quote_token"));
        assertTrue(warnings.stream().anyMatch(w->"PARCEL_DATA_MISSING".equals(w.get("code"))
                && a.equals(w.get("shop_id")) && "i1".equals(w.get("item_id")) && "s1".equals(w.get("sku_id"))));
        assertThrows(CheckoutException.class,()->service.verifyForPlace(buyer,dimInput,"any-token","req",null));

        // When shipment provides split missing lists, emit exact missing_fields per SKU
        when(shipment.quoteDetails(eq(a),anyMap(),anyMap(),anyList(),eq("req"),isNull()))
                .thenThrow(new CheckoutException("CHECKOUT_PARCEL_DATA_MISSING",
                        org.springframework.http.HttpStatus.CONFLICT,
                        "Parcel data missing",
                        Map.of("unavailable_reason","PARCEL_DATA_MISSING",
                                "missing_dimensions_sku_ids",List.of("s1"))));
        var splitWarn=service.preview(buyer,dimInput,"req",null);
        @SuppressWarnings("unchecked") var splitWarnings=(List<Map<String,Object>>)splitWarn.get("warnings");
        assertTrue(splitWarnings.stream().anyMatch(w->"PARCEL_DATA_MISSING".equals(w.get("code"))
                && a.equals(w.get("shop_id")) && "s1".equals(w.get("sku_id"))
                && List.of("DIMENSIONS").equals(w.get("missing_fields"))));

        // When shipment omits missing_sku_ids, emit shop-level warning without guessing SKU/item IDs
        when(shipment.quoteDetails(eq(a),anyMap(),anyMap(),anyList(),eq("req"),isNull()))
                .thenThrow(new CheckoutException("CHECKOUT_PARCEL_DATA_MISSING",
                        org.springframework.http.HttpStatus.CONFLICT,
                        "Parcel data missing",
                        Map.of("unavailable_reason","PARCEL_DATA_MISSING")));
        var shopLevel=service.preview(buyer,dimInput,"req",null);
        @SuppressWarnings("unchecked") var shopWarnings=(List<Map<String,Object>>)shopLevel.get("warnings");
        assertTrue(shopWarnings.stream().anyMatch(w->"PARCEL_DATA_MISSING".equals(w.get("code"))
                && a.equals(w.get("shop_id")) && !w.containsKey("sku_id") && !w.containsKey("item_id")));
    }
}
