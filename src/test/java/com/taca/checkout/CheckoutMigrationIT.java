package com.taca.checkout;

import static org.junit.jupiter.api.Assertions.*;
import com.taca.checkout.platform.UuidBinary;
import com.taca.checkout.platform.UuidV7;
import java.sql.DriverManager;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.testcontainers.mysql.MySQLContainer;

class CheckoutMigrationIT {
    @Test void upgradeFromV004PreservesGroups() throws Exception {
        try (var mysql=new MySQLContainer("mysql:8.4")) {
            mysql.start();
            var config=Flyway.configure().dataSource(mysql.getJdbcUrl(),mysql.getUsername(),mysql.getPassword());
            assertEquals(4,config.target("4").load().migrate().migrationsExecuted);
            var group=UuidV7.generate();
            try (var connection=DriverManager.getConnection(mysql.getJdbcUrl(),mysql.getUsername(),mysql.getPassword());
                 var insert=connection.prepareStatement("INSERT INTO checkout_groups (id,buyer_user_id,cart_id,idempotency_key,request_hash,payment_method,status,voucher_ids,grand_total,created_at,updated_at) VALUES (?,?,?, ?,?,'COD','PENDING','[]',0,NOW(6),NOW(6))")) {
                insert.setBytes(1,UuidBinary.encode(group)); insert.setBytes(2,UuidBinary.encode(UuidV7.generate()));
                insert.setString(3,"migration-cart"); insert.setString(4,"migration-key"); insert.setString(5,"0".repeat(64));
                assertEquals(1,insert.executeUpdate());
            }
            var latest=Flyway.configure().dataSource(mysql.getJdbcUrl(),mysql.getUsername(),mysql.getPassword()).load();
            assertEquals(1,latest.migrate().migrationsExecuted);
            assertEquals(0,latest.migrate().migrationsExecuted);
            try (var connection=DriverManager.getConnection(mysql.getJdbcUrl(),mysql.getUsername(),mysql.getPassword());
                 var statement=connection.prepareStatement("SELECT status FROM checkout_groups WHERE id=?")) {
                statement.setBytes(1,UuidBinary.encode(group));
                try (var rows=statement.executeQuery()) { assertTrue(rows.next()); assertEquals("PENDING",rows.getString(1)); }
            }
        }
    }
}
