package com.taca.checkout.pricing;

import com.taca.checkout.platform.CheckoutException;
import java.math.BigInteger;
import org.springframework.http.HttpStatus;

/** Extracts VAT already included in a discounted line amount. */
public final class TaxExtractor {
    private TaxExtractor() {}

    public static long extract(long discountedLine, Integer rateBps) {
        if (rateBps == null) throw new CheckoutException("CHECKOUT_DEPENDENCY_UNAVAILABLE",
                HttpStatus.SERVICE_UNAVAILABLE, "Product tax rate is missing");
        if (discountedLine < 0 || rateBps < 0) throw new IllegalArgumentException("Invalid tax input");
        BigInteger denominator = BigInteger.valueOf(10_000L + rateBps);
        BigInteger numerator = BigInteger.valueOf(discountedLine).multiply(BigInteger.valueOf(rateBps));
        return numerator.add(denominator.divide(BigInteger.TWO)).divide(denominator).longValueExact();
    }
}
