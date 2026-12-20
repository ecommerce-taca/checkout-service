package com.taca.checkout.integration;

import static org.junit.jupiter.api.Assertions.*;
import com.taca.checkout.platform.CheckoutException;
import java.time.Duration;
import org.junit.jupiter.api.Test;

class DependencyBudgetTest {
    @Test void nestedBudgetCannotExtendParentAndIsRestored() {
        assertEquals(Long.MAX_VALUE,DependencyBudget.remainingMillis());
        try (var outer=DependencyBudget.start(Duration.ofSeconds(2))) {
            long before=DependencyBudget.remainingMillis();
            try (var inner=DependencyBudget.start(Duration.ofSeconds(20))) {
                assertTrue(DependencyBudget.remainingMillis()<=before);
            }
            assertTrue(DependencyBudget.remainingMillis()<=before);
        }
        assertEquals(Long.MAX_VALUE,DependencyBudget.remainingMillis());
    }
    @Test void expiredBudgetFailsClosed() {
        try (var ignored=DependencyBudget.start(Duration.ZERO)) {
            assertEquals("CHECKOUT_DEPENDENCY_UNAVAILABLE",assertThrows(CheckoutException.class,
                    DependencyBudget::remainingMillis).code());
        }
    }
}
