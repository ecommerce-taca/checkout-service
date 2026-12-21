package com.taca.checkout.saga;

import java.util.concurrent.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.beans.factory.DisposableBean;
import com.taca.checkout.platform.CheckoutException;
import org.slf4j.MDC;

/** Bounds HTTP wait time while the idempotent saga continues or is recovered. */
@Component
public class PlaceRequestBudget implements DisposableBean {
    private final ExecutorService executor=new ThreadPoolExecutor(16,16,0,TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(32),new ThreadPoolExecutor.AbortPolicy());
    private final long millis;
    public PlaceRequestBudget(@Value("${checkout.place.response-budget-ms:8000}") long millis) {
        if(millis<1 || millis>9000) throw new IllegalArgumentException("Invalid checkout response budget");
        this.millis=millis;
    }
    public <T> T run(Callable<T> task) {
        Future<T> future;
        var context=MDC.getCopyOfContextMap();
        try { future=executor.submit(()->{
            var previous=MDC.getCopyOfContextMap();
            try {
                if (context==null) MDC.clear(); else MDC.setContextMap(context);
                return task.call();
            } finally {
                if (previous==null) MDC.clear(); else MDC.setContextMap(previous);
            }
        }); }
        catch(RejectedExecutionException e) {
            throw new CheckoutException("CHECKOUT_DEPENDENCY_UNAVAILABLE",HttpStatus.SERVICE_UNAVAILABLE,"Checkout busy");
        }
        try { return future.get(millis,TimeUnit.MILLISECONDS); }
        catch(TimeoutException e) { throw CheckoutPlaceService.progress(); }
        catch(InterruptedException e) { Thread.currentThread().interrupt(); throw CheckoutPlaceService.progress(); }
        catch(ExecutionException e) {
            if(e.getCause() instanceof RuntimeException r) throw r;
            throw new IllegalStateException(e.getCause());
        }
    }
    @Override public void destroy() { executor.shutdown(); }
}
