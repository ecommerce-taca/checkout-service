package com.taca.checkout.platform;

import static org.junit.jupiter.api.Assertions.*;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class UuidV7Test {
    @Test void generatedIdsRoundTripThroughBinaryStorage() {
        UUID id = UuidV7.generate();
        assertEquals(7, id.version());
        assertEquals(id, UuidBinary.decode(UuidBinary.encode(id)));
        assertThrows(IllegalArgumentException.class, () -> UuidV7.require(UUID.randomUUID()));
    }
}
