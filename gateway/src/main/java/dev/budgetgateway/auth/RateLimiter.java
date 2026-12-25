package dev.budgetgateway.auth;

import dev.budgetgateway.web.ApiException;
import java.time.LocalTime;
import java.time.ZoneOffset;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/** Fixed one-minute windows. A burst across the boundary can briefly reach twice the limit (accepted for v1). */
@Component
public class RateLimiter {
    private final JdbcClient db;

    RateLimiter(JdbcClient db) {
        this.db = db;
    }

    public void check(Team team) {
        // Not waiting for the disk is fine here: a Postgres crash could lose a few counts, but never money.
        int count = db.sql("""
                        INSERT INTO rate_windows (team_id, minute, count)
                        VALUES (:team, date_trunc('minute', now()), 1)
                        ON CONFLICT (team_id, minute) DO UPDATE SET count = rate_windows.count + 1
                        RETURNING count, set_config('synchronous_commit', 'off', true)
                        """)
                .param("team", team.id()).query((rs, n) -> rs.getInt("count")).single();
        if (count > team.requestsPerMinute()) {
            throw new ApiException(429, "rate_limited", "Too many requests this minute")
                    .withRetryAfter(60 - LocalTime.now(ZoneOffset.UTC).getSecond());
        }
    }
}
