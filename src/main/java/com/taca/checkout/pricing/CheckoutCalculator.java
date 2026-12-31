package com.taca.checkout.pricing;

import com.taca.checkout.platform.CheckoutException;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.springframework.http.HttpStatus;

/** Pure price calculation shared by preview and place. All money is integer VND. */
public final class CheckoutCalculator {
    public enum Scope { SHOP, PLATFORM, FREESHIP }
    public enum DiscountType { FIXED, PERCENT, FREESHIP }
    public record Item(String itemId, long unitPrice, int quantity, Integer taxRateBps) {}
    public record Shop(String shopId, long shippingFee, List<Item> items) {}
    public record Voucher(String voucherId, Scope scope, String shopId, DiscountType type,
                          long value, long minOrder, Long maxDiscount) {}
    public record LineAmount(String itemId, long lineTotal, long discountAllocated, long taxAmount,
                             long netAmount, int taxRateBps) {}
    public record ShopAmount(String shopId, long subtotal, long shopDiscount, long platformDiscount,
                             long shippingFee, long freeshipDiscount, long discount, long tax,
                             long grandTotal, Map<String, Long> voucherAllocations, List<LineAmount> items) {}
    public record Result(List<ShopAmount> orders, long grandTotal, long platformDiscount,
                         long freeshipDiscount, List<String> warnings) {}

    public Result calculate(List<Shop> shops, List<Voucher> vouchers) {
        Objects.requireNonNull(shops); Objects.requireNonNull(vouchers);
        if (shops.isEmpty()) throw new IllegalArgumentException("Empty cart");
        Map<String, Shop> byId = new LinkedHashMap<>();
        Map<String, Long> subtotals = new LinkedHashMap<>();
        Map<String, Long> shipping = new LinkedHashMap<>();
        for (Shop shop : shops.stream().sorted(Comparator.comparing(Shop::shopId)).toList()) {
            if (shop.shopId() == null || shop.shopId().isBlank() || shop.shippingFee() < 0
                    || shop.items() == null || shop.items().isEmpty() || byId.putIfAbsent(shop.shopId(), shop) != null)
                throw new IllegalArgumentException("Invalid shop");
            long subtotal = 0;
            Map<String, Boolean> seenItems = new HashMap<>();
            for (Item item : shop.items()) {
                if (item.itemId() == null || item.itemId().isBlank() || seenItems.putIfAbsent(item.itemId(), true) != null
                        || item.unitPrice() <= 0 || item.quantity() <= 0) throw new IllegalArgumentException("Invalid item");
                if (item.taxRateBps() == null) TaxExtractor.extract(0, null);
                if (item.taxRateBps() < 0) throw new IllegalArgumentException("Invalid tax rate");
                subtotal = Math.addExact(subtotal, Math.multiplyExact(item.unitPrice(), item.quantity()));
            }
            subtotals.put(shop.shopId(), subtotal);
            shipping.put(shop.shopId(), shop.shippingFee());
        }

        Map<String, Voucher> shopVouchers = new HashMap<>();
        Voucher platform = null, freeship = null;
        List<String> warnings = new ArrayList<>();
        for (Voucher voucher : vouchers) {
            validateVoucher(voucher);
            switch (voucher.scope()) {
                case SHOP -> {
                    if (!byId.containsKey(voucher.shopId())) { warnings.add("VOUCHER_NOT_APPLICABLE:" + voucher.voucherId()); continue; }
                    if (shopVouchers.putIfAbsent(voucher.shopId(), voucher) != null) throw slotConflict();
                }
                case PLATFORM -> { if (platform != null) throw slotConflict(); platform = voucher; }
                case FREESHIP -> { if (freeship != null) throw slotConflict(); freeship = voucher; }
            }
        }

        Map<String, Long> shopDiscounts = new LinkedHashMap<>(), goodsAfterShop = new LinkedHashMap<>();
        long totalSubtotal = 0, platformBase = 0, shipBase = 0;
        for (String id : byId.keySet()) {
            long subtotal = subtotals.get(id);
            Voucher voucher = shopVouchers.get(id);
            long discount = voucher == null || subtotal < voucher.minOrder() ? 0
                    : Math.min(discount(voucher, subtotal), subtotal - 1);
            if (voucher != null && subtotal < voucher.minOrder()) warnings.add("VOUCHER_NOT_APPLICABLE:" + voucher.voucherId());
            shopDiscounts.put(id, discount);
            long goods = Math.subtractExact(subtotal, discount);
            goodsAfterShop.put(id, goods);
            totalSubtotal = Math.addExact(totalSubtotal, subtotal);
            platformBase = Math.addExact(platformBase, goods);
            shipBase = Math.addExact(shipBase, shipping.get(id));
        }
        long requestedPlatform = platform == null || platformBase < platform.minOrder() ? 0
                : discount(platform, platformBase);
        if (platform != null && platformBase < platform.minOrder()) warnings.add("VOUCHER_NOT_APPLICABLE:" + platform.voucherId());
        Map<String, Long> rawPlatform = LargestRemainderAllocator.allocate(requestedPlatform, goodsAfterShop);
        Map<String, Long> platformAlloc = new LinkedHashMap<>();
        long actualPlatform = 0;
        for (String id : byId.keySet()) {
            long amount = Math.min(rawPlatform.get(id), goodsAfterShop.get(id) - 1);
            platformAlloc.put(id, amount);
            actualPlatform = Math.addExact(actualPlatform, amount);
        }
        long requestedFreeship = freeship == null || totalSubtotal < freeship.minOrder() ? 0
                : discount(freeship, shipBase);
        if (freeship != null && totalSubtotal < freeship.minOrder()) warnings.add("VOUCHER_NOT_APPLICABLE:" + freeship.voucherId());
        Map<String, Long> freeshipAlloc = LargestRemainderAllocator.allocate(requestedFreeship, shipping);
        long total = 0, allocatedPlatformCheck = 0, allocatedFreeshipCheck = 0;
        List<ShopAmount> orders = new ArrayList<>();
        for (String id : byId.keySet()) {
            Shop shop = byId.get(id);
            long goodsDiscount = Math.addExact(shopDiscounts.get(id), platformAlloc.get(id));
            Map<String, Long> lineWeights = new LinkedHashMap<>();
            for (Item item : shop.items().stream().sorted(Comparator.comparing(Item::itemId)).toList())
                lineWeights.put(item.itemId(), Math.multiplyExact(item.unitPrice(), item.quantity()));
            Map<String, Long> lineDiscounts = LargestRemainderAllocator.allocate(goodsDiscount, lineWeights);
            List<LineAmount> lines = new ArrayList<>();
            long tax = 0;
            for (Item item : shop.items().stream().sorted(Comparator.comparing(Item::itemId)).toList()) {
                long lineTotal = lineWeights.get(item.itemId());
                long lineNet = Math.subtractExact(lineTotal, lineDiscounts.get(item.itemId()));
                long lineTax = TaxExtractor.extract(lineNet, item.taxRateBps());
                tax = Math.addExact(tax, lineTax);
                lines.add(new LineAmount(item.itemId(), lineTotal, lineDiscounts.get(item.itemId()), lineTax, lineNet, item.taxRateBps()));
            }
            long shipNet = Math.subtractExact(shipping.get(id), freeshipAlloc.get(id));
            long grand = Math.addExact(Math.subtractExact(subtotals.get(id), goodsDiscount), shipNet);
            if (grand <= shipNet) throw new IllegalStateException("Payment goods invariant violated");
            Map<String, Long> applied = new LinkedHashMap<>();
            Voucher shopVoucher = shopVouchers.get(id);
            if (shopVoucher != null && shopDiscounts.get(id) > 0) applied.put(shopVoucher.voucherId(), shopDiscounts.get(id));
            if (platform != null && platformAlloc.get(id) > 0) applied.put(platform.voucherId(), platformAlloc.get(id));
            if (freeship != null && freeshipAlloc.get(id) > 0) applied.put(freeship.voucherId(), freeshipAlloc.get(id));
            orders.add(new ShopAmount(id, subtotals.get(id), shopDiscounts.get(id), platformAlloc.get(id),
                    shipping.get(id), freeshipAlloc.get(id), goodsDiscount, tax, grand, Map.copyOf(applied), List.copyOf(lines)));
            total = Math.addExact(total, grand);
            allocatedPlatformCheck = Math.addExact(allocatedPlatformCheck, platformAlloc.get(id));
            allocatedFreeshipCheck = Math.addExact(allocatedFreeshipCheck, freeshipAlloc.get(id));
        }
        if (allocatedPlatformCheck != actualPlatform || allocatedFreeshipCheck != requestedFreeship)
            throw new IllegalStateException("Voucher allocation mismatch");
        return new Result(List.copyOf(orders), total, actualPlatform, requestedFreeship, List.copyOf(warnings));
    }

    private static long discount(Voucher voucher, long base) {
        long candidate = switch (voucher.type()) {
            case PERCENT -> BigInteger.valueOf(base).multiply(BigInteger.valueOf(voucher.value()))
                    .divide(BigInteger.valueOf(100)).min(BigInteger.valueOf(base)).longValueExact();
            case FIXED, FREESHIP -> Math.min(voucher.value(), base);
        };
        return voucher.type() != DiscountType.PERCENT || voucher.maxDiscount() == null
                ? candidate : Math.min(candidate, voucher.maxDiscount());
    }

    private static void validateVoucher(Voucher voucher) {
        if (voucher == null || voucher.voucherId() == null || voucher.voucherId().isBlank()
                || voucher.scope() == null || voucher.type() == null || voucher.value() <= 0 || voucher.minOrder() < 0
                || voucher.maxDiscount() != null && voucher.maxDiscount() < 0
                || voucher.type() == DiscountType.PERCENT && voucher.value() > 100
                || voucher.scope() == Scope.SHOP && (voucher.shopId() == null || voucher.shopId().isBlank())
                || voucher.scope() != Scope.SHOP && voucher.shopId() != null
                || voucher.scope() == Scope.FREESHIP && voucher.type() == DiscountType.FIXED
                || voucher.scope() != Scope.FREESHIP && voucher.type() == DiscountType.FREESHIP)
            throw new IllegalArgumentException("Invalid voucher");
    }
    private static CheckoutException slotConflict() {
        return new CheckoutException("CHECKOUT_VOUCHER_SLOT_CONFLICT", HttpStatus.BAD_REQUEST, "Voucher slot conflict");
    }
}
