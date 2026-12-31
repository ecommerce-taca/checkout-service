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
        assertFalse(result.containsKey("quote_token"));
        assertFalse(result.containsKey("expires_at"));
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
}
