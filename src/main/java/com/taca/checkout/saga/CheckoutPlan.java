package com.taca.checkout.saga;

import com.taca.checkout.platform.UuidV7;
import com.taca.checkout.pricing.CheckoutCalculator;
import com.taca.checkout.preview.CheckoutPreviewService;
import java.util.*;

/** Builds the immutable Order request from the verified preview snapshot. */
public record CheckoutPlan(List<Child> children, Map<UUID,Long> discounts, Map<UUID,Long> versions,
                           Map<String,Object> root) {
    public record Child(UUID orderId, String shopId, Map<String,Object> order,
                        List<Map<String,Object>> inventoryItems, CheckoutCalculator.ShopAmount amount,
                        List<Map<String,Object>> items) {}

    @SuppressWarnings("unchecked")
    public static CheckoutPlan from(UUID buyer,String method,CheckoutPreviewService.Prepared prepared) {
        Map<String,Object> snapshot=prepared.snapshot();
        var items=(List<Map<String,Object>>)snapshot.get("items");
        var shops=(List<Map<String,Object>>)snapshot.get("shops");
        var vouchers=(List<Map<String,Object>>)snapshot.get("vouchers");
        Map<String,Map<String,Object>> byItem=new HashMap<>();
        for (var item:items) byItem.put((String)item.get("item_id"),item);
        List<CheckoutCalculator.Shop> priceShops=new ArrayList<>();
        for (var shop:shops) {
            String id=(String)shop.get("shop_id");
            var lines=items.stream().filter(i->id.equals(i.get("shop_id"))).map(i->
                    new CheckoutCalculator.Item((String)i.get("item_id"),num(i,"price"),
                            Math.toIntExact(num(i,"quantity")),Math.toIntExact(num(i,"tax_bps")))).toList();
            priceShops.add(new CheckoutCalculator.Shop(id,num(shop,"fee"),lines));
        }
        List<CheckoutCalculator.Voucher> specs=new ArrayList<>();
        Map<String,Map<String,Object>> voucherById=new HashMap<>();
        Map<UUID,Long> versions=new LinkedHashMap<>();
        for (var v:vouchers) {
            String id=(String)v.get("id");
            voucherById.put(id,v);
            versions.put(UUID.fromString(id),num(v,"version"));
            specs.add(new CheckoutCalculator.Voucher(id,CheckoutCalculator.Scope.valueOf((String)v.get("scope")),
                    (String)v.get("shop_id"),CheckoutCalculator.DiscountType.valueOf((String)v.get("type")),
                    num(v,"value"),num(v,"min_order"),v.get("max")==null?null:num(v,"max")));
        }
        var result=new CheckoutCalculator().calculate(priceShops,specs);
        Map<UUID,Long> discounts=new LinkedHashMap<>();
        List<Child> children=new ArrayList<>();
        for (var amount:result.orders()) {
            UUID orderId=UuidV7.generate();
            List<Map<String,Object>> orderItems=new ArrayList<>();
            Map<String,Long> stockQuantities=new TreeMap<>();
            for (var line:amount.items()) {
                var item=byItem.get(line.itemId());
                Map<String,Object> orderItem=map("order_item_id",UuidV7.generate().toString(),"product_id",item.get("product_id"),
                        "sku_id",item.get("sku_id"),"title_snapshot",item.get("title"),
                        "variant_label_snapshot",item.get("variant"),"seller_sku_snapshot",item.get("seller_sku"),
                        "unit_price",item.get("price"),"quantity",item.get("quantity"),"line_total",line.lineTotal(),
                        "tax_rate_bps",line.taxRateBps(),"tax_amount",line.taxAmount(),"discount_allocated",line.discountAllocated());
                for (String dim:List.of("weight_gram","length_mm","width_mm","height_mm"))
                    if (item.get(dim)!=null) orderItem.put(dim,item.get(dim));
                orderItems.add(orderItem);
                stockQuantities.merge((String)item.get("sku_id"),num(item,"quantity"),Math::addExact);
            }
            List<Map<String,Object>> stock=stockQuantities.entrySet().stream()
                    .map(e->map("sku_id",e.getKey(),"quantity",e.getValue())).toList();
            List<Map<String,Object>> applied=new ArrayList<>();
            amount.voucherAllocations().entrySet().stream().sorted(Map.Entry.comparingByKey()).forEach(e->{
                var v=voucherById.get(e.getKey());
                applied.add(map("voucher_id",e.getKey(),"scope",v.get("scope"),"code",v.get("code"),"discount_amount",e.getValue()));
                discounts.merge(UUID.fromString(e.getKey()),e.getValue(),Math::addExact);
            });
            String shopName=(String)byItem.get(amount.items().getFirst().itemId()).get("shop_name");
            var money=map("subtotal",amount.subtotal(),"shop_discount",amount.shopDiscount(),
                    "platform_discount",amount.platformDiscount(),"shipping_fee",amount.shippingFee(),
                    "freeship_discount",amount.freeshipDiscount(),"discount",
                    amount.discount(),"tax",amount.tax(),"grand_total",amount.grandTotal());
            var order=map("order_id",orderId.toString(),"shop",map("shop_id",amount.shopId(),"shop_name",shopName),
                    "items",orderItems,"amounts",money,"applied_vouchers",applied);
            children.add(new Child(orderId,amount.shopId(),order,stock,amount,orderItems));
        }
        var root=map("buyer",map("user_id",buyer.toString(),"email",snapshot.get("email")),
                "payment_method",method,"address_snapshot",snapshot.get("address"));
        return new CheckoutPlan(List.copyOf(children),discounts,versions,root);
    }
    static long num(Map<String,Object> m,String key) { return ((Number)m.get(key)).longValue(); }
    static Map<String,Object> map(Object... values) {
        Map<String,Object> result=new LinkedHashMap<>();
        for(int i=0;i<values.length;i+=2) result.put((String)values[i],values[i+1]);
        return result;
    }
}
