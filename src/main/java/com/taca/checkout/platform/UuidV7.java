package com.taca.checkout.platform;

import java.security.SecureRandom;
import java.time.Instant;
import java.util.UUID;

public final class UuidV7 {
    private static final SecureRandom RANDOM = new SecureRandom();
    private UuidV7() {}

    public static UUID generate() {
        long millis = Instant.now().toEpochMilli();
        long msb = (millis << 16) | 0x7000L | (RANDOM.nextInt(1 << 12) & 0xfffL);
        long lsb = 0x8000000000000000L | (RANDOM.nextLong() & 0x3fffffffffffffffL);
        return new UUID(msb, lsb);
    }

    public static UUID require(UUID id) {
        if (id == null || id.version() != 7) throw new IllegalArgumentException("UUIDv7 required");
        return id;
    }
}
