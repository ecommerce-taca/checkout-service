package com.taca.checkout.recovery;

import com.taca.checkout.integration.OrderClient;
import com.taca.checkout.platform.*;
import jakarta.servlet.http.HttpServletRequest;
import java.util.*;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.ObjectMapper;

@RestController
@RequestMapping("/api/v1/checkout")
public class CheckoutStatusController {
    private final JdbcTemplate db;
    private final OrderClient orders;
    public CheckoutStatusController(JdbcTemplate db,OrderClient orders) { this.db=db; this.orders=orders; }
    @GetMapping("/{id}/status")
    public Map<String,Object> status(@PathVariable UUID id,HttpServletRequest request) {
        UUID buyer=ActorContext.from(request).userId();
        var rows=db.queryForList("SELECT status FROM checkout_groups WHERE id=? AND buyer_user_id=?",
                String.class,UuidBinary.encode(id),UuidBinary.encode(buyer));
        if(rows.isEmpty()) throw new CheckoutException("CHECKOUT_GROUP_NOT_FOUND",HttpStatus.NOT_FOUND,"Checkout group not found");
        String state=rows.getFirst();
        Map<String,Object> data=new LinkedHashMap<>();
        data.put("checkout_group_id",id.toString()); data.put("status",state);
        if("ORDERS_CREATED".equals(state)) {
            var current=orders.lookup(id.toString(),(String)request.getAttribute("checkout.request_id"),request.getHeader("traceparent"));
            data.put("orders",current.get("orders"));
            if(current.containsKey("payment_next_action")) data.put("payment_next_action",current.get("payment_next_action"));
            else {
                String saved=db.queryForObject("SELECT response_snapshot FROM checkout_groups WHERE id=?",String.class,UuidBinary.encode(id));
                var action=new ObjectMapper().readTree(saved).path("payment_next_action");
                if(!action.isMissingNode()) data.put("payment_next_action",action);
            }
        }
        return Map.of("data",data,"meta",Map.of("request_id",request.getAttribute("checkout.request_id")));
    }
}
