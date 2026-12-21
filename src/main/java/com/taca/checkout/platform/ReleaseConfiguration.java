package com.taca.checkout.platform;

import java.util.List;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/** Refuse production startup with missing trust boundaries or dependency credentials. */
@Component
public class ReleaseConfiguration {
    public ReleaseConfiguration(Environment env) {
        String environment=env.getProperty("checkout.environment","local");
        if (!List.of("prod","production").contains(environment.toLowerCase(java.util.Locale.ROOT))) return;
        for (String key:List.of("checkout.security.internal-token","checkout.security.gateway-token",
                "checkout.quote.key-base64","checkout.upstream.cart.token","checkout.upstream.auth.token",
                "checkout.upstream.inventory.token","checkout.upstream.shipment.token","checkout.upstream.order.token")) {
            String value=env.getProperty(key,"");
            if (value.isBlank() || value.startsWith("replace-")) throw new IllegalStateException("Missing production configuration: "+key);
        }
        if ("MOCK".equalsIgnoreCase(env.getProperty("checkout.upstream.shipment.carrier","")))
            throw new IllegalStateException("MOCK carrier is disabled in production");
    }
}
