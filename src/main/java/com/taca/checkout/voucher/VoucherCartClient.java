package com.taca.checkout.voucher;

import com.taca.checkout.platform.CheckoutException;
import com.taca.checkout.integration.CartClient;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

@Component
public class VoucherCartClient {
    private final CartClient client;
    public VoucherCartClient(CartClient client) { this.client=client; }
    public Cart read(UUID buyer,String cartId,String itemIds,String requestId) {
        CartClient.Cart snapshot=client.read(buyer,itemIds,requestId,null);
        if (snapshot.cartId()==null || !snapshot.cartId().equals(cartId))
            throw new CheckoutException("CHECKOUT_INVALID_INPUT",HttpStatus.BAD_REQUEST,"Cart does not belong to buyer");
        List<CartItem> parsed=new ArrayList<>();
        for (CartClient.Item item:snapshot.items()) {
            parsed.add(new CartItem(item.itemId(),item.shopId(),Math.multiplyExact(item.unitPriceSnapshot(),item.quantity())));
        }
        return new Cart(parsed);
    }
    public record CartItem(String itemId,String shopId,long lineTotal) {}
    public record Cart(List<CartItem> items) {}
}
