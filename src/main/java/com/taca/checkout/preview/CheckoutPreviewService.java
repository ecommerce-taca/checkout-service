package com.taca.checkout.preview;

import com.taca.checkout.integration.*;
import com.taca.checkout.platform.CheckoutException;
import com.taca.checkout.pricing.CheckoutCalculator;
import com.taca.checkout.voucher.PreviewVoucherReader;
import java.time.Instant;
import java.util.*;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

@Service
public class CheckoutPreviewService {
    private final CartClient carts;
    private final CatalogClient catalog;
    private final AuthUserClient auth;
    private final InventoryClient inventory;
    private final ShipmentClient shipment;
    private final PreviewVoucherReader vouchers;
    private final QuoteTokenService tokens;
    private final CheckoutCalculator calculator=new CheckoutCalculator();

    public CheckoutPreviewService(CartClient carts,CatalogClient catalog,AuthUserClient auth,InventoryClient inventory,
            ShipmentClient shipment,PreviewVoucherReader vouchers,QuoteTokenService tokens) {
        this.carts=carts; this.catalog=catalog; this.auth=auth; this.inventory=inventory;
        this.shipment=shipment; this.vouchers=vouchers; this.tokens=tokens;
    }

    public Map<String,Object> preview(UUID buyer,Request input,String request,String trace) {
        Prepared result=prepare(buyer,input,request,trace);
        Map<String,Object> response=new LinkedHashMap<>(result.response());
        if (result.blocked()) return response;
        var issued=tokens.issue(buyer,result.snapshot(),result.quoteExpiry());
        response.put("quote_token",issued.token()); response.put("expires_at",issued.expiresAt().toString());
        return response;
    }

    /** Place must reload dependencies, verify this snapshot and reject unavailable items before mutations. */
    public Prepared verifyForPlace(UUID buyer,Request input,String token,String request,String trace) {
        Prepared result=prepare(buyer,input,request,trace);
        tokens.verify(token,buyer,result.snapshot());
        if (result.blocked()) throw new CheckoutException("CHECKOUT_PRODUCT_UNAVAILABLE",HttpStatus.CONFLICT,"Selected items unavailable");
        return result;
    }

    private Prepared prepare(UUID buyer,Request input,String request,String trace) {
        try (var budget=DependencyBudget.start(java.time.Duration.ofMillis(4500))) {
            return prepareWithinBudget(buyer,input,request,trace);
        }
    }

    private Prepared prepareWithinBudget(UUID buyer,Request input,String request,String trace) {
        validate(input);
        var cart=carts.read(buyer,String.join(",",input.selectedItemIds()),request,trace);
        if (cart.items().isEmpty()) throw new CheckoutException("CHECKOUT_CART_EMPTY",HttpStatus.CONFLICT,"Cart empty");
        if (!Objects.equals(cart.cartId(),input.cartId())) throw invalid();
        var address=auth.buyerAddress(buyer,input.addressId(),request,trace);
        List<Map<String,Object>> warnings=new ArrayList<>();
        Map<String,Object> snapshot=map("cart_id",cart.cartId(),"address_id",input.addressId().toString(),
                "address",address.addressSnapshot(),"email",address.email());
        List<Map<String,Object>> boundItems=new ArrayList<>();
        Map<String,CatalogClient.Product> products=new HashMap<>();
        List<CartClient.Item> valid=new ArrayList<>();
        boolean blocked=false;
        for (var item:cart.items().stream().sorted(Comparator.comparing(CartClient.Item::itemId)).toList()) {
            Map<String,Object> bound=map("item_id",item.itemId(),"product_id",item.productId(),"sku_id",item.skuId(),
                    "shop_id",item.shopId(),"quantity",item.quantity(),"revision",item.itemRevision(),
                    "cart_price",item.unitPriceSnapshot());
            boundItems.add(bound);
            try {
                var product=catalog.product(item.productId(),item.skuId(),item.shopId(),request,trace);
                products.put(item.itemId(),product);
                bound.put("price",product.unitPrice()); bound.put("tax_bps",product.taxRateBps());
                bound.put("title",product.title()); bound.put("variant",product.variantLabel());
                bound.put("seller_sku",product.sellerSku()); bound.put("shop_name",product.shopName());
                putShippingDimensions(bound,product);
                if (product.unitPrice()!=item.unitPriceSnapshot()) warnings.add(map("code","PRICE_CHANGED",
                        "item_id",item.itemId(),"old_price",item.unitPriceSnapshot(),"new_price",product.unitPrice()));
                valid.add(item);
            } catch (CheckoutException e) {
                if (!e.code().equals("CHECKOUT_PRODUCT_UNAVAILABLE")) throw e;
                warnings.add(map("code","ITEM_UNAVAILABLE","item_id",item.itemId())); blocked=true;
            }
        }
        snapshot.put("items",boundItems);
        Map<String,InventoryClient.Availability> stock=new HashMap<>();
        if (!valid.isEmpty()) for (var row:inventory.availability(valid.stream().map(CartClient.Item::skuId).toList(),request,trace))
            stock.put(row.skuId(),row);
        Map<String,List<CartClient.Item>> grouped=new TreeMap<>();
        for (var item:valid) {
            var availability=stock.get(item.skuId());
            if (!"ACTIVE".equals(availability.status()) || availability.availableQty()<item.quantity()) {
                warnings.add(map("code","STOCK_LOW","item_id",item.itemId(),"available_qty",availability.availableQty()));
                blocked=true;
            }
            grouped.computeIfAbsent(item.shopId(),ignored->new ArrayList<>()).add(item);
        }
        List<CheckoutCalculator.Shop> priceShops=new ArrayList<>();
        Map<String,List<Map<String,Object>>> displayItems=new TreeMap<>();
        Map<String,Boolean> codEnabledByShop=new HashMap<>();
        Map<String,ShipmentClient.Quote> quoteByShop=new HashMap<>();
        List<Map<String,Object>> boundShops=new ArrayList<>();
        Instant expiry=null;
        for (var group:grouped.entrySet()) {
            String shop=group.getKey();
            AuthUserClient.Pickup pickup;
            try { pickup=auth.pickup(UUID.fromString(shop),request,trace); }
            catch (CheckoutException e) {
                if (!e.code().equals("CHECKOUT_SHOP_WAREHOUSE_MISSING")) throw e;
                for (var item:group.getValue()) warnings.add(map("code","SHOP_WAREHOUSE_MISSING","shop_id",shop,"item_id",item.itemId()));
                blocked=true; continue;
            }
            List<Map<String,Object>> shippingItems=new ArrayList<>(), shown=new ArrayList<>();
            List<CheckoutCalculator.Item> lines=new ArrayList<>();
            for (var item:group.getValue()) {
                var product=products.get(item.itemId());
                Map<String,Object> shippingItem=map("sku_id",item.skuId(),"product_id",item.productId(),"title",product.title(),"quantity",item.quantity());
                putShippingDimensions(shippingItem,product);
                shippingItems.add(shippingItem);
                lines.add(new CheckoutCalculator.Item(item.itemId(),product.unitPrice(),item.quantity(),product.taxRateBps()));
                shown.add(map("item_id",item.itemId(),"product_id",item.productId(),"sku_id",item.skuId(),
                        "title",product.title(),"variant_label",product.variantLabel(),"unit_price",product.unitPrice(),
                        "quantity",item.quantity(),"line_total",Math.multiplyExact(product.unitPrice(),item.quantity()),
                        "available_qty",stock.get(item.skuId()).availableQty()));
            }
            ShipmentClient.Quote quote;
            try {
                quote=shipment.quoteDetails(shop,pickup.addressSnapshot(),address.addressSnapshot(),shippingItems,request,trace);
            } catch (CheckoutException e) {
                if (!"CHECKOUT_PARCEL_DATA_MISSING".equals(e.code())) throw e;
                Set<String> missingWeightSkus=extractSkuSet(e.details().get("missing_actual_weight_sku_ids"));
                Set<String> missingDimSkus=extractSkuSet(e.details().get("missing_dimensions_sku_ids"));
                Set<String> missingSkus=extractSkuSet(e.details().get("missing_sku_ids"));
                boolean hasSplitLists=!missingWeightSkus.isEmpty() || !missingDimSkus.isEmpty();
                boolean matchedAny=false;
                if (hasSplitLists) {
                    for (var item:group.getValue()) {
                        List<String> missingFields=new ArrayList<>();
                        if (missingWeightSkus.contains(item.skuId())) missingFields.add("WEIGHT");
                        if (missingDimSkus.contains(item.skuId())) missingFields.add("DIMENSIONS");
                        if (!missingFields.isEmpty()) {
                            warnings.add(map("code","PARCEL_DATA_MISSING","shop_id",shop,
                                    "item_id",item.itemId(),"sku_id",item.skuId(),"missing_fields",missingFields));
                            matchedAny=true;
                        }
                    }
                } else if (!missingSkus.isEmpty()) {
                    for (var item:group.getValue()) {
                        if (missingSkus.contains(item.skuId())) {
                            warnings.add(map("code","PARCEL_DATA_MISSING","shop_id",shop,
                                    "item_id",item.itemId(),"sku_id",item.skuId()));
                            matchedAny=true;
                        }
                    }
                }
                if (!matchedAny) {
                    warnings.add(map("code","PARCEL_DATA_MISSING","shop_id",shop));
                }
                blocked=true; continue;
            }
            quoteByShop.put(shop,quote);
            expiry=expiry==null || quote.expiresAt().isBefore(expiry)?quote.expiresAt():expiry;
            priceShops.add(new CheckoutCalculator.Shop(shop,quote.fee(),lines));
            displayItems.put(shop,shown);
            codEnabledByShop.put(shop,pickup.codEnabled());
            boundShops.add(map("shop_id",shop,"pickup",pickup.addressSnapshot(),"cod_enabled",pickup.codEnabled(),"fee",quote.fee()));
        }
        snapshot.put("shops",boundShops);
        var voucherResult=vouchers.read(buyer,input.voucherIds()==null?List.of():input.voucherIds());
        warnings.addAll(voucherResult.warnings());
        List<Map<String,Object>> boundVouchers=new ArrayList<>();
        for (var entry:voucherResult.entries()) {
            var v=entry.voucher();
            boundVouchers.add(map("id",v.voucherId(),"code",entry.code(),"scope",v.scope().name(),"shop_id",v.shopId(),"type",v.type().name(),
                    "value",v.value(),"min_order",v.minOrder(),"max",v.maxDiscount(),"version",entry.version()));
        }
        snapshot.put("vouchers",boundVouchers);
        snapshot.put("voucher_ids",input.voucherIds()==null?List.of():input.voucherIds().stream().sorted().toList());
        snapshot.put("blocked",blocked);
        List<Map<String,Object>> shops=new ArrayList<>();
        long subtotal=0,shipping=0,goodsDiscount=0,discount=0,shopDiscount=0,platformDiscount=0,freeshipDiscount=0,tax=0,total=0;
        if (!priceShops.isEmpty()) {
            var calculated=calculator.calculate(priceShops,voucherResult.entries().stream().map(PreviewVoucherReader.Entry::voucher).toList());
            for (String warning:calculated.warnings()) {
                String id=warning.substring(warning.indexOf(':')+1);
                String code=voucherResult.entries().stream().filter(e->e.voucher().voucherId().equals(id))
                        .map(PreviewVoucherReader.Entry::code).findFirst().orElse("");
                warnings.add(map("code","VOUCHER_NOT_APPLICABLE","voucher_id",id,"voucher_code",code));
            }
            for (var amount:calculated.orders()) {
                var items=displayItems.get(amount.shopId());
                String name=products.get((String)items.getFirst().get("item_id")).shopName();
                var shopQuote=quoteByShop.get(amount.shopId());
                Object estimate=shopQuote==null || shopQuote.minDays()==null?null
                        :map("min_days",shopQuote.minDays(),"max_days",shopQuote.maxDays());
                long netShipping=Math.subtractExact(amount.shippingFee(),amount.freeshipDiscount());
                long totalShopDiscount=Math.addExact(amount.discount(),amount.freeshipDiscount());
                shops.add(map("shop_id",amount.shopId(),"shop_name",name,"cod_enabled",codEnabledByShop.get(amount.shopId()),
                        "carrier",shipment.carrier(),"estimate",estimate,
                        "items",items,"subtotal",amount.subtotal(),
                        "shipping_fee",amount.shippingFee(),
                        "gross_shipping_fee",amount.shippingFee(),
                        "net_shipping_fee",netShipping,
                        "shop_discount",amount.shopDiscount(),
                        "platform_discount",amount.platformDiscount(),
                        "freeship_discount",amount.freeshipDiscount(),
                        "goods_discount",amount.discount(),
                        "total_discount",totalShopDiscount,
                        "discount",totalShopDiscount,
                        "tax",amount.tax(),"shop_total",amount.grandTotal(),"grand_total",amount.grandTotal()));
                subtotal=Math.addExact(subtotal,amount.subtotal()); shipping=Math.addExact(shipping,amount.shippingFee());
                shopDiscount=Math.addExact(shopDiscount,amount.shopDiscount());
                platformDiscount=Math.addExact(platformDiscount,amount.platformDiscount());
                freeshipDiscount=Math.addExact(freeshipDiscount,amount.freeshipDiscount());
                goodsDiscount=Math.addExact(goodsDiscount,amount.discount());
                discount=Math.addExact(discount,totalShopDiscount);
                tax=Math.addExact(tax,amount.tax()); total=Math.addExact(total,amount.grandTotal());
            }
        }
        long netTotalShipping=Math.subtractExact(shipping,freeshipDiscount);
        var summary=map("subtotal",subtotal,"shipping_fee",shipping,
                "gross_shipping_fee",shipping,"net_shipping_fee",netTotalShipping,"total_shipping_fee",netTotalShipping,
                "shop_discount",shopDiscount,"platform_discount",platformDiscount,"freeship_discount",freeshipDiscount,
                "goods_discount",goodsDiscount,"total_discount",discount,
                "discount",discount,"tax",tax,"grand_total",total,"currency","VND");
        snapshot.put("summary",map("subtotal",subtotal,"shipping_fee",shipping,
                "goods_discount",goodsDiscount,"freeship_discount",freeshipDiscount,"total_discount",discount,
                "discount",discount,"tax",tax,"grand_total",total,"currency","VND"));
        return new Prepared(map("blocked",blocked,"shops",shops,"summary",summary,"warnings",warnings),snapshot,expiry,blocked);
    }

    public Map<String,Object> shippingFee(UUID buyer,UUID shop,UUID addressId,List<ShippingItem> items,String request,String trace) {
        if (items==null || items.isEmpty() || items.size()>100) throw invalid();
        var address=auth.buyerAddress(buyer,addressId,request,trace);
        var pickup=auth.pickup(shop,request,trace);
        List<Map<String,Object>> lines=new ArrayList<>();
        for (var item:items) {
            if (item.quantity()<1 || item.quantity()>999) throw invalid();
            var p=catalog.product(item.productId().toString(),item.skuId().toString(),shop.toString(),request,trace);
            Map<String,Object> line=map("product_id",p.productId(),"sku_id",p.skuId(),"title",p.title(),"quantity",item.quantity());
            putShippingDimensions(line,p);
            lines.add(line);
        }
        var quote=shipment.quoteDetails(shop.toString(),pickup.addressSnapshot(),address.addressSnapshot(),lines,request,trace);
        Object estimate=quote.minDays()==null?null:map("min_days",quote.minDays(),"max_days",quote.maxDays());
        return map("shipping_fee",quote.fee(),"currency","VND","estimate",estimate,"quote_expires_at",quote.expiresAt().toString());
    }

    private static void validate(Request input) {
        if (input==null || input.cartId()==null || input.cartId().isBlank() || input.cartId().length()>128 || input.addressId()==null
                || input.selectedItemIds()==null || input.selectedItemIds().isEmpty() || input.selectedItemIds().size()>100
                || input.selectedItemIds().stream().anyMatch(id->id==null || !id.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}"))
                || new HashSet<>(input.selectedItemIds()).size()!=input.selectedItemIds().size()
                || input.voucherIds()!=null && (input.voucherIds().stream().anyMatch(Objects::isNull)
                    || input.voucherIds().size()>102 || new HashSet<>(input.voucherIds()).size()!=input.voucherIds().size())) throw invalid();
    }
    private static Set<String> extractSkuSet(Object raw) {
        Set<String> set=new LinkedHashSet<>();
        if (raw instanceof List<?> list) {
            for (Object entry:list) if (entry instanceof String s && !s.isBlank()) set.add(s.trim());
        }
        return set;
    }
    private static void putShippingDimensions(Map<String,Object> target,CatalogClient.Product product) {
        if (product.weightGram()!=null) target.put("weight_gram",product.weightGram());
        if (product.lengthMm()!=null) target.put("length_mm",product.lengthMm());
        if (product.widthMm()!=null) target.put("width_mm",product.widthMm());
        if (product.heightMm()!=null) target.put("height_mm",product.heightMm());
    }
    static Map<String,Object> map(Object... values) {
        Map<String,Object> result=new LinkedHashMap<>();
        for (int i=0;i<values.length;i+=2) result.put((String)values[i],values[i+1]);
        return result;
    }
    static CheckoutException invalid() { return new CheckoutException("CHECKOUT_INVALID_INPUT",HttpStatus.BAD_REQUEST,"Invalid checkout input"); }
    public record Request(String cartId,List<String> selectedItemIds,UUID addressId,List<String> voucherIds) {}
    public record ShippingItem(UUID productId,UUID skuId,int quantity) {}
    public record Prepared(Map<String,Object> response,Map<String,Object> snapshot,Instant quoteExpiry,boolean blocked) {}
}
