package com.taca.checkout.preview;

import static org.junit.jupiter.api.Assertions.*;

import com.taca.checkout.platform.CheckoutException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class QuoteTokenServiceTest {
    private final String oldKey=key("a"),newKey=key("b");
    private final Instant now=Instant.parse("2026-12-20T10:00:00Z");
    private final UUID buyer=UUID.randomUUID();
    private final Map<String,Object> snapshot=Map.of("address",Map.of("line1","Private address"),
            "items",List.of(Map.of("revision",7,"price",90000,"tax",1000)),"fee",20000);

    @Test void bindsBuyerAndEverySnapshotFieldWithoutExposingPii() {
        var service=service("old",oldKey,"","",now);
        var issued=service.issue(buyer,snapshot,now.plusSeconds(1000));
        assertEquals(now.plusSeconds(300),issued.expiresAt());
        service.verify(issued.token(),buyer,snapshot);
        String payload=new String(Base64.getUrlDecoder().decode(issued.token().split("\\.")[1]),StandardCharsets.UTF_8);
        assertFalse(payload.contains("Private address"));
        assertFalse(payload.contains(buyer.toString()));
        assertThrows(CheckoutException.class,()->service.verify(issued.token(),UUID.randomUUID(),snapshot));
        for (String field:List.of("address","items","fee")) {
            var changed=new LinkedHashMap<>(snapshot); changed.put(field,"changed");
            assertEquals("CHECKOUT_PRICE_CHANGED",assertThrows(CheckoutException.class,
                    ()->service.verify(issued.token(),buyer,changed)).code());
        }
        var reordered=new LinkedHashMap<String,Object>();
        reordered.put("fee",20000); reordered.put("items",snapshot.get("items")); reordered.put("address",snapshot.get("address"));
        service.verify(issued.token(),buyer,reordered);
        assertThrows(CheckoutException.class,()->service.verify(issued.token()+"x",buyer,snapshot));
    }

    @Test void rotatesKeysAndEnforcesExpiry() {
        var old=service("old",oldKey,"","",now);
        var issued=old.issue(buyer,snapshot,now.plusSeconds(60));
        var rotated=service("new",newKey,"old",oldKey,now.plusSeconds(30));
        rotated.verify(issued.token(),buyer,snapshot);
        var fresh=rotated.issue(buyer,snapshot,null);
        assertTrue(fresh.token().startsWith("new."));
        assertThrows(CheckoutException.class,()->service("new",newKey,"","",now).verify(issued.token(),buyer,snapshot));
        assertThrows(CheckoutException.class,()->service("new",newKey,"old",oldKey,now.plusSeconds(60)).verify(issued.token(),buyer,snapshot));
        assertThrows(CheckoutException.class,()->service("old","","","",now).issue(buyer,snapshot,null));
        assertThrows(IllegalArgumentException.class,()->service("old","YQ==","","",now));
    }
    private QuoteTokenService service(String id,String key,String previous,String previousKey,Instant at) {
        return new QuoteTokenService(id,key,previous,previousKey,Clock.fixed(at,ZoneOffset.UTC));
    }
    private static String key(String value) { return Base64.getEncoder().encodeToString(value.repeat(32).getBytes(StandardCharsets.UTF_8)); }
}
