package com.taca.checkout.platform;

import java.time.Duration;
import java.util.Map;
import java.util.Properties;
import org.apache.kafka.clients.admin.AdminClient;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class HealthController {
    private final JdbcTemplate jdbc;
    private final String brokers;
    public HealthController(JdbcTemplate jdbc, @Value("${spring.kafka.bootstrap-servers}") String brokers) {
        this.jdbc = jdbc;
        this.brokers = brokers;
    }
    @GetMapping("/health/live")
    public Map<String, String> live() { return Map.of("status", "UP"); }

    @GetMapping("/health/ready")
    public ResponseEntity<Map<String, String>> ready() {
        try {
            jdbc.queryForObject("SELECT 1", Integer.class);
            Properties properties = new Properties();
            properties.put(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, brokers);
            properties.put(AdminClientConfig.REQUEST_TIMEOUT_MS_CONFIG, 1500);
            properties.put(AdminClientConfig.DEFAULT_API_TIMEOUT_MS_CONFIG, 2000);
            try (AdminClient admin = AdminClient.create(properties)) {
                admin.describeCluster().nodes().get(Duration.ofSeconds(2).toMillis(),
                        java.util.concurrent.TimeUnit.MILLISECONDS);
            }
            return ResponseEntity.ok(Map.of("status", "UP"));
        } catch (Exception exception) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(Map.of("status", "DOWN"));
        }
    }
}
