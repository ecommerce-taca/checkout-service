package com.taca.checkout.saga;

import static org.junit.jupiter.api.Assertions.*;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;

class PlaceRequestBudgetTest {
    @Test void propagatesRequestContextToWorker() {
        var budget=new PlaceRequestBudget(2000);
        try {
            MDC.put("request_id","request-123");
            assertEquals("request-123",budget.run(()->MDC.get("request_id")));
            MDC.clear();
            assertNull(budget.run(()->MDC.get("request_id")));
        } finally { MDC.clear(); budget.destroy(); }
    }
}
