package com.taca.checkout.integration;

import com.taca.checkout.platform.CheckoutException;
import java.time.Duration;
import org.springframework.http.HttpStatus;

/** Per-thread deadline for read-only dependency calls. */
public final class DependencyBudget implements AutoCloseable {
    private static final ThreadLocal<Long> DEADLINE=new ThreadLocal<>();
    private final Long previous;
    private DependencyBudget(Duration duration) {
        previous=DEADLINE.get();
        long deadline=System.nanoTime()+duration.toNanos();
        DEADLINE.set(previous==null?deadline:Math.min(previous,deadline));
    }
    public static DependencyBudget start(Duration duration) { return new DependencyBudget(duration); }
    public static long remainingMillis() {
        Long deadline=DEADLINE.get();
        if (deadline==null) return Long.MAX_VALUE;
        long remaining=(deadline-System.nanoTime())/1_000_000;
        if (remaining<2) throw new CheckoutException("CHECKOUT_DEPENDENCY_UNAVAILABLE",HttpStatus.SERVICE_UNAVAILABLE,"Dependency budget exceeded");
        return remaining;
    }
    @Override public void close() { if (previous==null) DEADLINE.remove(); else DEADLINE.set(previous); }
}
