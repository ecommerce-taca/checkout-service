package com.taca.checkout;

import static org.junit.jupiter.api.Assertions.*;
import com.taca.checkout.platform.UuidBinary;
import com.taca.checkout.platform.UuidV7;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.utility.DockerImageName;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@Testcontainers
@AutoConfigureMockMvc
@SpringBootTest(properties = {"checkout.security.internal-token=test-internal", "checkout.security.gateway-token=test-gateway"})
class FoundationIntegrationIT {
    @Container static final MySQLContainer MYSQL = new MySQLContainer("mysql:8.4");
    @Container static final KafkaContainer KAFKA = new KafkaContainer(DockerImageName.parse("apache/kafka:3.9.1"));
    @DynamicPropertySource
    static void dependencies(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", MYSQL::getJdbcUrl);
        registry.add("spring.datasource.username", MYSQL::getUsername);
        registry.add("spring.datasource.password", MYSQL::getPassword);
        registry.add("spring.kafka.bootstrap-servers", KAFKA::getBootstrapServers);
    }
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate transactions;
    @Autowired MockMvc http;

    @Test void migrationHealthAndTransactionalOutbox() throws Exception {
        http.perform(get("/health/live")).andExpect(status().isOk());
        http.perform(get("/health/ready")).andExpect(status().isOk());
        UUID group = UuidV7.generate(), buyer = UuidV7.generate(), event = UuidV7.generate();
        transactions.executeWithoutResult(status -> {
            jdbc.update("INSERT INTO checkout_groups (id,buyer_user_id,cart_id,idempotency_key,request_hash,payment_method,status,voucher_ids,grand_total,created_at,updated_at) VALUES (?,?,?,?,?,'COD','PENDING','[]',0,?,?)",
                    UuidBinary.encode(group), UuidBinary.encode(buyer), "cart-test", group.toString(), "0".repeat(64),
                    Timestamp.from(Instant.now()), Timestamp.from(Instant.now()));
            jdbc.update("INSERT INTO outbox_events (event_id,aggregate_type,aggregate_id,event_type,schema_version,payload,occurred_at) VALUES (?,'CHECKOUT',?,'foundation.test',1,'{}',?)",
                    UuidBinary.encode(event), UuidBinary.encode(group), Timestamp.from(Instant.now()));
        });
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM checkout_groups WHERE id=?", Integer.class, UuidBinary.encode(group)));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM outbox_events WHERE event_id=?", Integer.class, UuidBinary.encode(event)));
    }

    @Test void internalRoutesRequireToken() throws Exception {
        http.perform(get("/api/v1/internal/probe")).andExpect(status().isUnauthorized());
        http.perform(get("/api/v1/internal/probe").header("X-Internal-Service-Token","wrong"))
                .andExpect(status().isUnauthorized());
        http.perform(get("/api/v1/internal/probe").header("X-Internal-Service-Token","test-internal"))
                .andExpect(status().isNotFound());
        http.perform(get("/api/v1/checkout/preview").header("X-User-ID",UUID.randomUUID()))
                .andExpect(status().isUnauthorized());
    }
}
