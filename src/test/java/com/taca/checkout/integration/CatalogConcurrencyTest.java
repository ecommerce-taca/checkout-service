package com.taca.checkout.integration;

import static org.junit.jupiter.api.Assertions.*;
import com.sun.net.httpserver.HttpServer;
import com.taca.checkout.platform.CheckoutException;
import java.net.InetSocketAddress;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;

class CatalogConcurrencyTest {
    @Test void saturatedClientRejectsAndReleasesPermit() throws Exception {
        var entered=new CountDownLatch(1);
        var release=new CountDownLatch(1);
        var server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        server.createContext("/",exchange->{
            entered.countDown();
            try { release.await(3,TimeUnit.SECONDS); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            byte[] body="{\"data\":{}}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type","application/json");
            exchange.sendResponseHeaders(200,body.length);
            try (var out=exchange.getResponseBody()) { out.write(body); }
        });
        server.start();
        try (var executor=Executors.newSingleThreadExecutor()) {
            var client=new CatalogClient("http://127.0.0.1:"+server.getAddress().getPort(),"",1);
            var first=executor.submit(()->assertThrows(CheckoutException.class,()->client.product("p","s","shop",null,null)));
            assertTrue(entered.await(2,TimeUnit.SECONDS));
            try {
                assertEquals("CHECKOUT_DEPENDENCY_UNAVAILABLE",assertThrows(CheckoutException.class,
                        ()->client.product("p","s","shop",null,null)).code());
            } finally { release.countDown(); }
            first.get(3,TimeUnit.SECONDS);
            assertNotEquals("CHECKOUT_DEPENDENCY_UNAVAILABLE",assertThrows(CheckoutException.class,
                    ()->client.product("p","s","shop",null,null)).code());
        } finally { release.countDown(); server.stop(0); }
    }
}
