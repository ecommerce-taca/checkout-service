package com.taca.checkout.voucher;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.taca.checkout.platform.CheckoutException;
import jakarta.servlet.http.HttpServletRequest;
import java.util.*;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/internal/checkout-groups")
public class VoucherRecalculateController {
    private final VoucherRecalculateService service;
    public VoucherRecalculateController(VoucherRecalculateService service) { this.service=service; }
    @PostMapping("/{id}/recalculate")
    public Map<String,Object> recalculate(@PathVariable UUID id,@RequestHeader(value="Idempotency-Key",required=false) String key,
            @RequestBody Body body,HttpServletRequest request) {
        if(key==null || !key.matches("[A-Za-z0-9._:-]{1,128}") || body==null) throw invalid();
        return Map.of("data",service.recalculate(id,key,body),"meta",
                Map.of("request_id",request.getAttribute("checkout.request_id")));
    }
    public record Body(@JsonProperty("cancelled_order_ids") List<UUID> cancelled,
                       @JsonProperty("remaining_orders") List<Remaining> remaining) {}
    public record Remaining(@JsonProperty("order_id") UUID id,@JsonProperty("payment_captured") Boolean captured) {}
    static CheckoutException invalid() { return new CheckoutException("CHECKOUT_INVALID_INPUT",HttpStatus.BAD_REQUEST,"Invalid cancellation"); }
}
