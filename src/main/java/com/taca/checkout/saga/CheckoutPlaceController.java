package com.taca.checkout.saga;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.taca.checkout.platform.ActorContext;
import com.taca.checkout.preview.CheckoutPreviewService;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/checkout")
public class CheckoutPlaceController {
    private final CheckoutPlaceService service;
    private final PlaceRequestBudget budget;
    public CheckoutPlaceController(CheckoutPlaceService service,PlaceRequestBudget budget) { this.service=service; this.budget=budget; }

    @PostMapping
    public ResponseEntity<Map<String,Object>> place(@RequestBody PlaceBody body,
            @RequestHeader(value="Idempotency-Key",required=false) String key,HttpServletRequest request) {
        UUID buyer=ActorContext.from(request).userId();
        if (body==null) throw CheckoutPlaceService.invalid();
        UUID address;
        try {
            address=UUID.fromString(body.addressId());
            if (!address.toString().equals(body.addressId())) throw new IllegalArgumentException();
        } catch (RuntimeException e) { throw CheckoutPlaceService.invalid(); }
        var input=new CheckoutPreviewService.Request(body.cartId(),body.selectedItemIds(),address,body.voucherIds());
        String requestId=(String)request.getAttribute("checkout.request_id"), trace=request.getHeader("traceparent");
        var data=budget.run(()->service.place(buyer,key,input,body.paymentMethod(),body.quoteToken(),requestId,trace));
        return ResponseEntity.status(HttpStatus.CREATED).body(Map.of("data",data,"meta",
                Map.of("request_id",request.getAttribute("checkout.request_id"))));
    }
    public record PlaceBody(@JsonProperty("cart_id") String cartId,
            @JsonProperty("selected_item_ids") List<String> selectedItemIds,
            @JsonProperty("address_id") String addressId,@JsonProperty("voucher_ids") List<String> voucherIds,
            @JsonProperty("payment_method") String paymentMethod,@JsonProperty("quote_token") String quoteToken) {}
}
