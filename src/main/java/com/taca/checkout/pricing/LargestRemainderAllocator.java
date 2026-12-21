package com.taca.checkout.pricing;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Allocates integer VND without losing a dong; equal remainders use stable IDs. */
public final class LargestRemainderAllocator {
    private LargestRemainderAllocator() {}

    public static Map<String, Long> allocate(long amount, Map<String, Long> weights) {
        if (amount < 0 || weights.isEmpty()) throw new IllegalArgumentException("Invalid allocation");
        long total = 0;
        for (long weight : weights.values()) {
            if (weight < 0) throw new IllegalArgumentException("Negative weight");
            total = Math.addExact(total, weight);
        }
        if (amount > 0 && total == 0) throw new IllegalArgumentException("Zero allocation base");
        List<Share> shares = new ArrayList<>();
        long assigned = 0;
        for (var entry : weights.entrySet()) {
            BigInteger product = BigInteger.valueOf(amount).multiply(BigInteger.valueOf(entry.getValue()));
            BigInteger[] parts = total == 0 ? new BigInteger[]{BigInteger.ZERO, BigInteger.ZERO}
                    : product.divideAndRemainder(BigInteger.valueOf(total));
            long floor = parts[0].longValueExact();
            assigned = Math.addExact(assigned, floor);
            shares.add(new Share(entry.getKey(), floor, parts[1]));
        }
        long remaining = Math.subtractExact(amount, assigned);
        shares.sort(Comparator.comparing(Share::remainder).reversed().thenComparing(Share::id));
        for (int i = 0; i < remaining; i++) shares.get(i).amount++;
        shares.sort(Comparator.comparing(Share::id));
        Map<String, Long> result = new LinkedHashMap<>();
        long check = 0;
        for (Share share : shares) {
            result.put(share.id, share.amount);
            check = Math.addExact(check, share.amount);
        }
        if (check != amount) throw new IllegalStateException("Allocation mismatch");
        return result;
    }

    private static final class Share {
        final String id;
        long amount;
        final BigInteger remainder;
        Share(String id, long amount, BigInteger remainder) {
            this.id = id; this.amount = amount; this.remainder = remainder;
        }
        String id() { return id; }
        BigInteger remainder() { return remainder; }
    }
}
