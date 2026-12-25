package dev.budgetgateway.request;

import java.util.concurrent.TimeUnit;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Drops saved responses and keys after 24 hours, and old rate-limit counters. Never touches money. */
@Component
public class RetentionJob {
    private final JdbcClient db;

    RetentionJob(JdbcClient db) {
        this.db = db;
    }

    @Scheduled(fixedDelay = 10, initialDelay = 1, timeUnit = TimeUnit.MINUTES)
    public void run() {
        db.sql("""
                        UPDATE requests SET idempotency_key = NULL, saved_response = NULL
                         WHERE idempotency_key IS NOT NULL AND created_at < now() - make_interval(secs => :kept)
                        """)
                .param("kept", RequestStore.KEPT_FOR.toSeconds()).update();
        db.sql("DELETE FROM rate_windows WHERE minute < now() - interval '1 hour'").update();
    }
}
