package com.taca.checkout.preview;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.taca.checkout.platform.ActorContext;
import jakarta.servlet.http.HttpServletRequest;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/checkout")
public class CheckoutPreviewController {
    private final CheckoutPreviewService service;
    public CheckoutPreviewController(CheckoutPreviewService service) { this.service=service; }

    @GetMapping("/shipping-fee")
    public Map<String,Object> shipping(@RequestParam(name="from_shop_id") String shop,
            @RequestParam(name="to_address_id") String address,@RequestParam(name="items") List<String> raw,
            HttpServletRequest request) {
        UUID buyer=ActorContext.from(request).userId();
        if (raw.size()>100) throw CheckoutPreviewService.invalid();
        List<CheckoutPreviewService.ShippingItem> items=raw.stream().map(value->{
            String[] parts=value.split(":",-1);
            if (parts.length!=3) throw CheckoutPreviewService.invalid();
            try {
                return new CheckoutPreviewService.ShippingItem(id(parts[0]),id(parts[1]),Integer.parseInt(parts[2]));
            } catch (NumberFormatException e) { throw CheckoutPreviewService.invalid(); }
        }).toList();
        return envelope(service.shippingFee(buyer,id(shop),id(address),items,
                requestId(request),request.getHeader("traceparent")),request);
    }

    @PostMapping("/preview")
    public Map<String,Object> preview(@RequestBody PreviewBody body,HttpServletRequest request) {
        UUID buyer=ActorContext.from(request).userId();
        if (body==null) throw CheckoutPreviewService.invalid();
        var input=new CheckoutPreviewService.Request(body.cartId(),body.selectedItemIds(),id(body.addressId()),body.voucherIds());
        return envelope(service.preview(buyer,input,requestId(request),request.getHeader("traceparent")),request);
    }
    private static UUID id(String value) {
        try {
            UUID parsed=UUID.fromString(value);
            if (!parsed.toString().equals(value)) throw new IllegalArgumentException();
            return parsed;
        } catch (RuntimeException e) { throw CheckoutPreviewService.invalid(); }
    }
    private static String requestId(HttpServletRequest request) { return (String)request.getAttribute("checkout.request_id"); }
    private static Map<String,Object> envelope(Object data,HttpServletRequest request) {
        Map<String,Object> meta=new LinkedHashMap<>(); meta.put("request_id",requestId(request));
        return Map.of("data",data,"meta",meta);
    }
    public record PreviewBody(@JsonProperty("cart_id") String cartId,
            @JsonProperty("selected_item_ids") List<String> selectedItemIds,
            @JsonProperty("address_id") String addressId,@JsonProperty("voucher_ids") List<String> voucherIds) {}
}
