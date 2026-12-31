package com.taca.checkout.pricing;

import static com.taca.checkout.pricing.CheckoutCalculator.DiscountType.*;
import static com.taca.checkout.pricing.CheckoutCalculator.Scope.*;
import static org.junit.jupiter.api.Assertions.*;

import com.taca.checkout.platform.CheckoutException;
import com.taca.checkout.pricing.CheckoutCalculator.*;
import java.util.List;
import java.util.Map;
import java.util.Random;
import org.junit.jupiter.api.Test;

class CheckoutCalculatorTest {
    private final CheckoutCalculator calculator = new CheckoutCalculator();
    private static Shop shop(String id, long price, long ship, Integer tax) {
        return new Shop(id, ship, List.of(new Item(id + "-item", price, 1, tax)));
    }
    private static Voucher voucher(String id, Scope scope, String shop, DiscountType type, long value, long min, Long max) {
        return new Voucher(id, scope, shop, type, value, min, max);
    }
    private static ShopAmount order(Result result, String id) {
        return result.orders().stream().filter(o -> o.shopId().equals(id)).findFirst().orElseThrow();
    }

    @Test void coCalc01GoldenMultiShop() {
        Result r = calculator.calculate(List.of(shop("A",800_000,30_000,1000),shop("B",400_000,30_000,1000)),List.of(
                voucher("shop",SHOP,"A",FIXED,300_000,0,null),
                voucher("platform",PLATFORM,null,FIXED,200_000,0,null),
                voucher("ship",Scope.FREESHIP,null,DiscountType.FREESHIP,60_000,0,null)));
        assertEquals(388_889,order(r,"A").grandTotal()); assertEquals(311_111,order(r,"B").grandTotal());
        assertEquals(700_000,r.grandTotal()); assertEquals(111_111,order(r,"A").platformDiscount());
        assertEquals(88_889,order(r,"B").platformDiscount());
        assertEquals(411_111,order(r,"A").discount());
        assertEquals(order(r,"A").discount(),order(r,"A").items().getFirst().discountAllocated());
    }
    @Test void coCalc02AllocationProperty() {
        Random random = new Random(42);
        for (int i=0;i<100;i++) {
            List<Shop> shops = List.of(shop("a",random.nextInt(1,100_000),0,0),
                    shop("b",random.nextInt(1,100_000),0,0),shop("c",random.nextInt(1,100_000),0,0));
            List<Voucher> vouchers = List.of(voucher("p",PLATFORM,null,PERCENT,random.nextInt(1,101),0,null));
            Result r = calculator.calculate(shops,vouchers);
            assertEquals(r.platformDiscount(),r.orders().stream().mapToLong(ShopAmount::platformDiscount).sum());
            assertEquals(r.grandTotal(),r.orders().stream().mapToLong(ShopAmount::grandTotal).sum());
            assertTrue(r.orders().stream().allMatch(o -> o.subtotal()-o.discount()>=1));
            assertEquals(r,calculator.calculate(shops,vouchers));
        }
    }
    @Test void coCalc03RemainderAndTieBreak() {
        assertEquals(Map.of("a",2L,"b",1L,"c",1L),LargestRemainderAllocator.allocate(4,Map.of("a",1L,"b",1L,"c",1L)));
        Map<String,Long> weights=Map.of("a",1L,"b",2L,"c",3L);
        assertEquals(LargestRemainderAllocator.allocate(5,weights),LargestRemainderAllocator.allocate(5,weights));
    }
    @Test void coCalc04PercentCap() { assertEquals(1_000_000,calculator.calculate(List.of(shop("a",50_000_000,0,0)),
            List.of(voucher("p",PLATFORM,null,PERCENT,8,0,1_000_000L))).platformDiscount()); }
    @Test void coCalc05PercentNoCap() { assertEquals(4_000_000,calculator.calculate(List.of(shop("a",50_000_000,0,0)),
            List.of(voucher("p",PLATFORM,null,PERCENT,8,0,null))).platformDiscount()); }
    @Test void coCalc06GoodsFloor() { ShopAmount o=calculator.calculate(List.of(shop("a",200_000,0,0)),
            List.of(voucher("s",SHOP,"a",FIXED,300_000,0,null))).orders().getFirst();
        assertEquals(199_999,o.shopDiscount()); assertEquals(1,o.grandTotal()); }
    @Test void coCalc07FreeshipCap() { Result r=calculator.calculate(List.of(shop("a",10,30_000,0),shop("b",10,30_000,0)),
            List.of(voucher("f",Scope.FREESHIP,null,DiscountType.FREESHIP,100_000,0,null)));
        assertEquals(60_000,r.freeshipDiscount()); assertTrue(r.orders().stream().allMatch(o -> o.shippingFee()>=o.freeshipDiscount())); }
    @Test void coCalc08PlatformMinimumAfterShop() { Result r=calculator.calculate(List.of(shop("a",1_200_000,0,0)),List.of(
            voucher("s",SHOP,"a",FIXED,300_000,0,null),voucher("p",PLATFORM,null,FIXED,100_000,1_000_000,null)));
        assertEquals(0,r.platformDiscount()); assertEquals(900_000,r.grandTotal()); }
    @Test void coCalc09VatHalfUp() { assertEquals(96_545,TaxExtractor.extract(1_062_000,1000));
        assertEquals(1,TaxExtractor.extract(6,2000)); }
    @Test void coCalc10TaxPerLine() { Result r=calculator.calculate(List.of(new Shop("a",0,List.of(
            new Item("x",110,1,1000),new Item("y",105,1,500)))),List.of());
        assertEquals(15,r.orders().getFirst().tax()); assertEquals(215,r.grandTotal()); }
    @Test void coCalc11NullTaxFailsZeroAllowed() { CheckoutException error=assertThrows(CheckoutException.class,
            ()->calculator.calculate(List.of(shop("a",10,0,null)),List.of()));
        assertEquals("CHECKOUT_DEPENDENCY_UNAVAILABLE",error.code());
        assertEquals(0,calculator.calculate(List.of(shop("a",10,0,0)),List.of()).orders().getFirst().tax()); }
    @Test void coCalc12SameInputSameSnapshot() { List<Shop> shops=List.of(shop("a",100,10,1000));
        List<Voucher> vouchers=List.of(voucher("p",PLATFORM,null,FIXED,20,0,null));
        assertEquals(calculator.calculate(shops,vouchers),calculator.calculate(shops,vouchers)); }
    @Test void coCalc13SlotConflict() { CheckoutException e=assertThrows(CheckoutException.class,()->calculator.calculate(
            List.of(shop("a",100,0,0)),List.of(voucher("p1",PLATFORM,null,FIXED,1,0,null),voucher("p2",PLATFORM,null,FIXED,1,0,null))));
        assertEquals("CHECKOUT_VOUCHER_SLOT_CONFLICT",e.code()); }
    @Test void coCalc14UnknownShopWarning() { Result r=calculator.calculate(List.of(shop("a",100,0,0)),
            List.of(voucher("s",SHOP,"missing",FIXED,20,0,null)));
        assertEquals(100,r.grandTotal()); assertEquals(List.of("VOUCHER_NOT_APPLICABLE:s"),r.warnings()); }
    @Test void coCalc15ThreeShopVouchers() { Result r=calculator.calculate(List.of(shop("a",100,0,0),shop("b",200,0,0),shop("c",300,0,0)),
            List.of(voucher("sa",SHOP,"a",FIXED,10,0,null),voucher("sb",SHOP,"b",FIXED,20,0,null),voucher("sc",SHOP,"c",FIXED,30,0,null)));
        assertEquals(90,order(r,"a").grandTotal()); assertEquals(180,order(r,"b").grandTotal()); assertEquals(270,order(r,"c").grandTotal()); }
    @Test void platformCapDoesNotRedistributeAndOverflowFails() {
        Result r=calculator.calculate(List.of(shop("a",1,0,0),shop("b",100,0,0)),
                List.of(voucher("p",PLATFORM,null,FIXED,101,0,null)));
        assertEquals(99,r.platformDiscount()); assertEquals(1,order(r,"a").grandTotal());
        assertThrows(ArithmeticException.class,()->calculator.calculate(List.of(
                new Shop("a",0,List.of(new Item("i",Long.MAX_VALUE,2,0)))),List.of()));
    }
    @Test void lineAllocationAndVatProperties() {
        Random random = new Random(85);
        for (int i=0;i<100;i++) {
            Shop shop = new Shop("a",random.nextInt(100),List.of(
                    new Item("x",random.nextInt(1,10_000),1,1000),
                    new Item("y",random.nextInt(1,10_000),1,500),
                    new Item("z",random.nextInt(1,10_000),1,0)));
            Result r=calculator.calculate(List.of(shop),List.of(voucher("p",PLATFORM,null,PERCENT,random.nextInt(1,101),0,null)));
            ShopAmount o=r.orders().getFirst();
            assertEquals(o.discount(),o.items().stream().mapToLong(LineAmount::discountAllocated).sum());
            assertEquals(o.tax(),o.items().stream().mapToLong(LineAmount::taxAmount).sum());
            assertEquals(o.subtotal(),o.items().stream().mapToLong(LineAmount::lineTotal).sum());
            assertEquals(o.grandTotal(),o.subtotal()-o.discount()+o.shippingFee()-o.freeshipDiscount());
            assertTrue(o.grandTotal()>o.shippingFee()-o.freeshipDiscount());
        }
    }

    @Test void freeshipMinOrderUsesSubtotalNotShippingFee() {
        Voucher freeship = voucher("fs1", Scope.FREESHIP, null, DiscountType.FREESHIP, 30_000, 200_000, null);

        // subtotal > minOrder, shipBase < minOrder -> eligible and discounted
        Result above = calculator.calculate(List.of(shop("a", 300_000, 30_000, 0)), List.of(freeship));
        assertEquals(30_000, above.freeshipDiscount());
        assertEquals(300_000, above.grandTotal());
        assertTrue(above.warnings().isEmpty());

        // subtotal == minOrder (exact boundary), shipBase < minOrder -> eligible
        Result exact = calculator.calculate(List.of(shop("a", 200_000, 25_000, 0)), List.of(freeship));
        assertEquals(25_000, exact.freeshipDiscount());
        assertEquals(200_000, exact.grandTotal());
        assertTrue(exact.warnings().isEmpty());

        // subtotal < minOrder -> ineligible
        Result below = calculator.calculate(List.of(shop("a", 199_999, 25_000, 0)), List.of(freeship));
        assertEquals(0, below.freeshipDiscount());
        assertEquals(224_999, below.grandTotal());
        assertEquals(List.of("VOUCHER_NOT_APPLICABLE:fs1"), below.warnings());

        // shipBase > minOrder, subtotal < minOrder -> still ineligible
        Result highShipLowGoods = calculator.calculate(List.of(shop("a", 150_000, 250_000, 0)), List.of(freeship));
        assertEquals(0, highShipLowGoods.freeshipDiscount());
        assertEquals(400_000, highShipLowGoods.grandTotal());
        assertEquals(List.of("VOUCHER_NOT_APPLICABLE:fs1"), highShipLowGoods.warnings());

        // multi-shop: each shop subtotal < minOrder, combined subtotal >= minOrder -> eligible
        Result multi = calculator.calculate(
                List.of(shop("a", 120_000, 20_000, 0), shop("b", 100_000, 20_000, 0)),
                List.of(freeship));
        assertEquals(30_000, multi.freeshipDiscount());
        assertTrue(multi.warnings().isEmpty());
        assertEquals(15_000, order(multi, "a").freeshipDiscount());
        assertEquals(15_000, order(multi, "b").freeshipDiscount());
    }

    @Test void freeshipEdgeCasesZeroShippingBelowValuePercentCapAndShopDiscount() {
        Voucher fixedShip = voucher("fs-fixed", Scope.FREESHIP, null, DiscountType.FREESHIP, 50_000, 200_000, null);

        // shippingFee == 0 with subtotal >= minOrder -> eligible (no warning), discount is 0
        Result zeroShip = calculator.calculate(List.of(shop("a", 250_000, 0, 0)), List.of(fixedShip));
        assertEquals(0, zeroShip.freeshipDiscount());
        assertEquals(250_000, zeroShip.grandTotal());
        assertTrue(zeroShip.warnings().isEmpty());

        // shippingFee < voucher value -> discount capped at actual shippingFee
        Result lowerShip = calculator.calculate(List.of(shop("a", 250_000, 18_000, 0)), List.of(fixedShip));
        assertEquals(18_000, lowerShip.freeshipDiscount());
        assertEquals(250_000, lowerShip.grandTotal());
        assertTrue(lowerShip.warnings().isEmpty());

        // PERCENT freeship with max_discount_amount cap
        Voucher percentCap = voucher("fs-pct", Scope.FREESHIP, null, DiscountType.PERCENT, 50, 200_000, 20_000L);
        Result capped = calculator.calculate(List.of(shop("a", 300_000, 60_000, 0)), List.of(percentCap));
        assertEquals(20_000, capped.freeshipDiscount());
        assertEquals(340_000, capped.grandTotal());
        assertTrue(capped.warnings().isEmpty());

        // PERCENT freeship where calculated percent is below max_discount_amount
        Result uncapped = calculator.calculate(List.of(shop("a", 300_000, 30_000, 0)), List.of(percentCap));
        assertEquals(15_000, uncapped.freeshipDiscount());
        assertEquals(315_000, uncapped.grandTotal());
        assertTrue(uncapped.warnings().isEmpty());

        // FREESHIP minOrder checks gross subtotal (before shop discount), matching BuyerVoucherService,
        // while PLATFORM minOrder remains based on goods after shop discount
        Result withShopDiscount = calculator.calculate(
                List.of(shop("a", 250_000, 30_000, 0)),
                List.of(
                        voucher("s1", SHOP, "a", FIXED, 100_000, 200_000, null),
                        voucher("p1", PLATFORM, null, FIXED, 20_000, 200_000, null),
                        fixedShip));
        assertEquals(100_000, order(withShopDiscount, "a").shopDiscount());
        assertEquals(0, withShopDiscount.platformDiscount());
        assertEquals(30_000, withShopDiscount.freeshipDiscount());
        assertEquals(List.of("VOUCHER_NOT_APPLICABLE:p1"), withShopDiscount.warnings());
        assertEquals(150_000, withShopDiscount.grandTotal());
    }
}
