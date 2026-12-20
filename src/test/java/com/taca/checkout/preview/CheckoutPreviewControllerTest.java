package com.taca.checkout.preview;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.taca.checkout.platform.ApiExceptionHandler;
import com.taca.checkout.platform.RequestContextFilter;
import com.taca.checkout.platform.UuidV7;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import tools.jackson.databind.ObjectMapper;

class CheckoutPreviewControllerTest {
    private final CheckoutPreviewService service=mock(CheckoutPreviewService.class);
    private final String buyer=UuidV7.generate().toString(), address=UuidV7.generate().toString();
    private MockMvc mvc;
    @BeforeEach void setup() {
        mvc=MockMvcBuilders.standaloneSetup(new CheckoutPreviewController(service))
                .setControllerAdvice(new ApiExceptionHandler())
                .addFilters(new RequestContextFilter("internal","gateway",new ObjectMapper())).build();
    }
    @Test void previewRequiresGatewayAndBuyerAndReturnsEnvelope() throws Exception {
        when(service.preview(any(),any(),anyString(),isNull())).thenReturn(Map.of("quote_token","signed"));
        String body="{\"cart_id\":\"cart\",\"selected_item_ids\":[\"item\"],\"address_id\":\""+address+"\",\"voucher_ids\":[]}";
        mvc.perform(post("/api/v1/checkout/preview").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isUnauthorized());
        mvc.perform(post("/api/v1/checkout/preview").header("X-Gateway-Service-Token","gateway")
                .contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(status().isUnauthorized());
        mvc.perform(post("/api/v1/checkout/preview").header("X-Gateway-Service-Token","gateway")
                .header("X-User-ID",buyer).header("X-Request-ID","request-1")
                .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.quote_token").value("signed"))
                .andExpect(jsonPath("$.meta.request_id").value("request-1"));
        verify(service).preview(eq(java.util.UUID.fromString(buyer)),argThat(r->r.selectedItemIds().equals(java.util.List.of("item"))
                && r.addressId().toString().equals(address)),eq("request-1"),isNull());
    }
    @Test void shippingParsesRepeatedItemsAndRejectsBadInput() throws Exception {
        String shop=UuidV7.generate().toString(),product=UuidV7.generate().toString(),sku=UuidV7.generate().toString();
        when(service.shippingFee(any(),any(),any(),anyList(),anyString(),isNull())).thenReturn(Map.of("shipping_fee",30000));
        mvc.perform(get("/api/v1/checkout/shipping-fee").header("X-Gateway-Service-Token","gateway")
                .header("X-User-ID",buyer).param("from_shop_id",shop).param("to_address_id",address)
                .param("items",product+":"+sku+":2",product+":"+sku+":1"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.shipping_fee").value(30000));
        mvc.perform(get("/api/v1/checkout/shipping-fee").header("X-Gateway-Service-Token","gateway")
                .header("X-User-ID",buyer).param("from_shop_id",shop).param("to_address_id",address)
                .param("items","broken")).andExpect(status().isBadRequest());
        mvc.perform(post("/api/v1/checkout/preview").header("X-Gateway-Service-Token","gateway")
                .header("X-User-ID",buyer).contentType(MediaType.APPLICATION_JSON).content("{"))
                .andExpect(status().isBadRequest());
    }
}
