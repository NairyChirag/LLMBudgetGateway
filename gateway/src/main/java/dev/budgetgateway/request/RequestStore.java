package dev.budgetgateway.request;

import dev.budgetgateway.config.GatewayProperties;
import dev.budgetgateway.web.ApiException;
import java.time.Duration;
import java.util.Arrays;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/** Records every request, and uses that record to stop a repeated one from running twice. */
@Component
public class RequestStore {
    static final Duration KEPT_FOR = Duration.ofHours(24);

    private final JdbcClient db;
    private final TransactionTemplate transaction;
    private final Duration holdTtl;

    RequestStore(JdbcClient db, TransactionTemplate transaction, GatewayProperties properties) {
        this.db = db;
        this.transaction = transaction;
        this.holdTtl = properties.holdTtl();
    }

    /** @param savedResponse set when the answer already exists and nothing should run */
    public record Start(UUID requestId, String savedResponse) {
    }

    private record Existing(UUID id, byte[] bodyHash, boolean streamed, String state, String savedResponse,
                            boolean expired, boolean charged) {
    }

    /** @param key the idempotency key, or null */
    public Start begin(UUID teamId, String key, byte[] bodyHash, String model, boolean streamed) {
        return transaction.execute(status -> {
            while (true) {
                UUID id = UUID.randomUUID();
                // If another transaction is inserting the same key, this waits for it to commit.
                int inserted = db.sql("""
                                INSERT INTO requests (id, team_id, idempotency_key, body_hash, model, streamed, state)
                                VALUES (:id, :team, :key, :hash, :model, :streamed, 'RUNNING')
                                ON CONFLICT (team_id, idempotency_key) DO NOTHING
                                """)
                        .param("id", id).param("team", teamId).param("key", key).param("hash", bodyHash)
                        .param("model", model).param("streamed", streamed).update();
                if (inserted == 1) {
                    return new Start(id, null);
                }
                // Empty if the key was let go in between. Then the insert will work.
                var existing = db.sql("""
                                SELECT id, body_hash, streamed, state, saved_response,
                                       created_at < now() - make_interval(secs => :kept) AS expired,
                                       EXISTS (SELECT 1 FROM attempts a
                                                WHERE a.request_id = r.id AND a.state <> 'RELEASED') AS charged
                                  FROM requests r
                                 WHERE team_id = :team AND idempotency_key = :key
                                   FOR UPDATE
                                """)
                        .param("kept", KEPT_FOR.toSeconds()).param("team", teamId).param("key", key)
                        .query(Existing.class).optional();
                if (existing.isPresent()) {
                    if (existing.get().expired()) {
                        forget(existing.get().id());
                    } else {
                        return reuse(existing.get(), bodyHash);
                    }
                }
            }
        });
    }

    private Start reuse(Existing earlier, byte[] bodyHash) {
        if (!Arrays.equals(earlier.bodyHash(), bodyHash)) {
            throw new ApiException(422, "idempotency_key_reused", "This key was used with a different body");
        }
        switch (earlier.state()) {
            case "RUNNING" -> throw conflict(earlier, "request_running", "The original request is still running");
            case "SUCCEEDED" -> {
                if (earlier.streamed()) {
                    throw conflict(earlier, "stream_not_replayed", "The original was streamed and cannot be replayed");
                }
                return new Start(earlier.id(), earlier.savedResponse());
            }
            default -> {
                if (earlier.charged()) {
                    throw conflict(earlier, "failed_after_charge",
                            "The original failed but may have been billed. Use a new key to try again");
                }
                db.sql("UPDATE requests SET state = 'RUNNING', outcome = NULL, finished_at = NULL, started_at = now() WHERE id = :id")
                        .param("id", earlier.id()).update();
                return new Start(earlier.id(), null);
            }
        }
    }

    private static ApiException conflict(Existing earlier, String code, String message) {
        return new ApiException(409, code, message).withRequestId(earlier.id());
    }

    private void forget(UUID id) {
        db.sql("UPDATE requests SET idempotency_key = NULL, saved_response = NULL WHERE id = :id")
                .param("id", id).update();
    }

    /** Response text is stored only when the request has an idempotency key. */
    public void succeeded(UUID id, String response) {
        db.sql("""
                        UPDATE requests SET state = 'SUCCEEDED', outcome = 'ok', finished_at = now(),
                               saved_response = CASE WHEN idempotency_key IS NULL OR streamed THEN NULL ELSE :response END
                         WHERE id = :id
                        """)
                .param("response", response).param("id", id).update();
    }

    /**
     * Fails requests whose gateway died, so their idempotency keys are not stuck on "still running". A live
     * request always has an attempt that has not expired, or started less than one hold lifetime ago.
     */
    public void failAbandoned() {
        db.sql("""
                        UPDATE requests r SET state = 'FAILED', outcome = 'gateway_stopped', finished_at = now()
                         WHERE state = 'RUNNING' AND started_at < now() - make_interval(secs => :ttl)
                           AND NOT EXISTS (SELECT 1 FROM attempts a WHERE a.request_id = r.id
                                              AND (a.state IN ('HELD', 'IN_FLIGHT') OR a.expires_at > now()))
                        """)
                .param("ttl", holdTtl.toMillis() / 1000.0).update();
    }

    public void failed(UUID id, String outcome) {
        db.sql("UPDATE requests SET state = 'FAILED', outcome = :outcome, finished_at = now() WHERE id = :id")
                .param("outcome", outcome).param("id", id).update();
    }
}
