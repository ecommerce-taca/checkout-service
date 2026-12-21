package com.taca.checkout.platform;

import static org.junit.jupiter.api.Assertions.*;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

class ReleaseConfigurationTest {
    @Test void productionRequiresCredentials() {
        var env=new MockEnvironment().withProperty("checkout.environment","production");
        assertThrows(IllegalStateException.class,()->new ReleaseConfiguration(env));
    }
    @Test void localCanStartWithoutProductionSecrets() {
        assertDoesNotThrow(()->new ReleaseConfiguration(new MockEnvironment()));
    }
    @Test void traceRejectsZeroIdsAndMalformedValues() {
        assertFalse(RequestContextFilter.validTrace("00-"+"0".repeat(32)+"-"+"1".repeat(16)+"-01"));
        assertFalse(RequestContextFilter.validTrace("invalid"));
        assertTrue(RequestContextFilter.validTrace("00-"+"1".repeat(32)+"-"+"2".repeat(16)+"-01"));
    }
}
