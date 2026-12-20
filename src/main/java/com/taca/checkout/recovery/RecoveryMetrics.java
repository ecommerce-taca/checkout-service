package com.taca.checkout.recovery;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Cached operational signals. Scrapes never query the database. */
@Component
public class RecoveryMetrics {
    private final JdbcTemplate db;
    private final MeterRegistry metrics;
    private final AtomicLong pending=new AtomicLong(), outboxDlq=new AtomicLong(), sagaDlq=new AtomicLong(),
            oldestSeconds=new AtomicLong(), refreshed=new AtomicLong();

    public RecoveryMetrics(JdbcTemplate db, MeterRegistry metrics) {
        this.db=db; this.metrics=metrics;
        Gauge.builder("checkout.outbox.pending",pending,AtomicLong::get).register(metrics);
        Gauge.builder("checkout.outbox.dlq",outboxDlq,AtomicLong::get).register(metrics);
        Gauge.builder("checkout.saga.dlq",sagaDlq,AtomicLong::get).register(metrics);
        Gauge.builder("checkout.outbox.oldest.seconds",oldestSeconds,AtomicLong::get).register(metrics);
        Gauge.builder("checkout.recovery.last.refresh.seconds",refreshed,AtomicLong::get).register(metrics);
    }

    @Scheduled(fixedDelayString="${checkout.metrics.refresh-ms:15000}")
    public void refresh() {
        try {
            var row=db.queryForMap("SELECT COUNT(*) AS pending, COALESCE(SUM(dlq_at IS NOT NULL),0) AS dlq, COALESCE(MAX(TIMESTAMPDIFF(SECOND,occurred_at,NOW(6))),0) AS age FROM outbox_events WHERE published_at IS NULL");
            Long groups=db.queryForObject("SELECT COUNT(*) FROM checkout_groups WHERE recovery_dlq=TRUE",Long.class);
            pending.set(((Number)row.get("pending")).longValue());
            outboxDlq.set(((Number)row.get("dlq")).longValue());
            oldestSeconds.set(Math.max(0,((Number)row.get("age")).longValue()));
            sagaDlq.set(groups==null?0:groups);
            refreshed.set(Instant.now().getEpochSecond());
        } catch (RuntimeException failure) {
            metrics.counter("checkout.recovery.metrics", "result","refresh_failed").increment();
        }
    }
}
