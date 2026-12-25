package dev.budgetgateway.budget;

import dev.budgetgateway.request.RequestStore;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Finishes what a crashed gateway left behind. Safe to run on several gateways at once. */
@Component
public class ExpiredHoldCleanup {
    private static final Logger log = LoggerFactory.getLogger(ExpiredHoldCleanup.class);

    private final JdbcClient db;
    private final BudgetLedger ledger;
    private final RequestStore requests;

    ExpiredHoldCleanup(JdbcClient db, BudgetLedger ledger, RequestStore requests) {
        this.db = db;
        this.ledger = ledger;
        this.requests = requests;
    }

    private record Expired(UUID id, String state) {
    }

    /** HELD was never sent, so it is released. IN_FLIGHT may have been billed, so it is charged in full. */
    @Scheduled(fixedDelay = 30, timeUnit = TimeUnit.SECONDS)
    public void sweep() {
        var expired = db.sql("""
                SELECT id, state FROM attempts
                 WHERE state IN ('HELD', 'IN_FLIGHT') AND expires_at < now()
                 ORDER BY expires_at
                """).query(Expired.class).list();
        for (Expired attempt : expired) {
            // An expired HELD can no longer become IN_FLIGHT, so the state read above still decides correctly.
            boolean finished = attempt.state().equals("HELD")
                    ? ledger.release(attempt.id(), "expired before sending")
                    : ledger.settleUnknown(attempt.id(), "expired in flight", null);
            if (finished) {
                log.warn("Cleaned up attempt {} that expired while {}", attempt.id(), attempt.state());
            }
        }
        requests.failAbandoned();
    }
}
