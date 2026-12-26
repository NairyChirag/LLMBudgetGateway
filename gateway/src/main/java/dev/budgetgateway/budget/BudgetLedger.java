package dev.budgetgateway.budget;

import dev.budgetgateway.auth.Team;
import dev.budgetgateway.chat.ChatRequest;
import dev.budgetgateway.config.GatewayProperties;
import dev.budgetgateway.provider.ModelTarget;
import dev.budgetgateway.provider.Usage;
import dev.budgetgateway.web.ApiException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.ToLongFunction;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Everything that moves money. Each method is one short transaction, and none is open while a provider call runs.
 *
 * <p>The finishing methods (settle and release) return true if they finished the attempt. They return false, and
 * leave the budget alone, if another process already did. They never throw when the database is down: retries
 * continue in the background, and after that the cleanup job takes over.
 */
@Component
public class BudgetLedger {
    private static final Logger log = LoggerFactory.getLogger(BudgetLedger.class);
    private static final int BYTES_PER_MESSAGE = 16;
    private static final int RETRIES = 3;

    private final JdbcClient db;
    private final TransactionTemplate transaction;
    private final Duration holdTtl;
    private final Duration providerDeadline;

    BudgetLedger(JdbcClient db, TransactionTemplate transaction, GatewayProperties properties) {
        this.db = db;
        this.transaction = transaction;
        this.holdTtl = properties.holdTtl();
        this.providerDeadline = properties.providerDeadline();
    }

    private record Attempt(UUID teamId, LocalDate period, String provider, String model, long holdAmount,
                           long maxInputTokens, long inputPrice, long outputPrice) {
    }

    /**
     * Sets aside the most one attempt can cost.
     *
     * @return the new attempt's id
     * @throws ApiException 402 when the budget cannot cover it
     */
    public UUID placeHold(UUID requestId, Team team, ChatRequest chat, ModelTarget target) {
        long maxInputTokens = maxInputTokens(chat);
        long amount = Math.addExact(Math.multiplyExact(maxInputTokens, target.inputPrice()),
                Math.multiplyExact((long) chat.maxTokens(), target.outputPrice()));
        LocalDate period = LocalDate.now(ZoneOffset.UTC).withDayOfMonth(1);
        UUID attemptId = UUID.randomUUID();
        // The check, the update and the new attempt are one statement. Two requests can never spend the same
        // money, and the budget row, which all of a team's requests share, is locked as briefly as possible.
        var hold = db.sql("""
                        WITH reserved AS (
                            UPDATE budgets
                               SET held = held + :amount
                             WHERE team_id = :team AND period = :period
                               AND spent + held + :amount <= limit_amount
                            RETURNING team_id, period)
                        INSERT INTO attempts (id, request_id, team_id, period, provider, model, hold_amount,
                                              max_input_tokens, input_price, output_price, state, expires_at)
                        SELECT :id, :request, team_id, period, :provider, :model, :amount,
                               :maxInput, :inputPrice, :outputPrice, 'HELD', now() + make_interval(secs => :ttl)
                          FROM reserved
                        """)
                .param("id", attemptId).param("request", requestId).param("team", team.id())
                .param("period", period).param("provider", target.provider()).param("model", target.model())
                .param("amount", amount).param("maxInput", maxInputTokens)
                .param("inputPrice", target.inputPrice()).param("outputPrice", target.outputPrice())
                .param("ttl", seconds(holdTtl));
        if (hold.update() == 1) {
            return attemptId;
        }
        // Either there is no money, or this is the team's first request of the month.
        db.sql("""
                        INSERT INTO budgets (team_id, period, limit_amount) VALUES (:team, :period, :limit)
                        ON CONFLICT (team_id, period) DO NOTHING
                        """)
                .param("team", team.id()).param("period", period).param("limit", team.monthlyLimit()).update();
        if (hold.update() == 1) {
            return attemptId;
        }
        throw new ApiException(402, "budget_exceeded", "The team's remaining budget cannot cover this request");
    }

    /** Tokenizers never produce more tokens than bytes, so the byte count is a safe ceiling. */
    private static long maxInputTokens(ChatRequest chat) {
        long bytes = 0;
        for (ChatRequest.Message message : chat.messages()) {
            bytes += message.content().getBytes(StandardCharsets.UTF_8).length + BYTES_PER_MESSAGE;
        }
        return bytes;
    }

    /**
     * HELD to IN_FLIGHT. False means the provider must not be called: the hold is gone, or so old that the call
     * could outlast it.
     */
    public boolean markInFlight(UUID attemptId) {
        return db.sql("""
                        UPDATE attempts SET state = 'IN_FLIGHT', sent_at = now()
                         WHERE id = :id AND state = 'HELD' AND expires_at > now() + make_interval(secs => :deadline)
                        """)
                .param("id", attemptId).param("deadline", seconds(providerDeadline)).update() == 1;
    }

    /**
     * The provider reported usage: charge the real cost, even in the unlikely case that it is above the hold. Usage
     * too large to be a cost at all tells us nothing, so then the full hold is charged.
     */
    public boolean settleActual(UUID attemptId, Usage usage, Duration latency) {
        try {
            return settleReported(attemptId, usage, latency);
        } catch (ArithmeticException e) {
            log.error("ALERT: attempt {} reported impossible usage: {}", attemptId, usage);
            return settleUnknown(attemptId, "impossible usage", latency);
        }
    }

    private boolean settleReported(UUID attemptId, Usage usage, Duration latency) {
        return settle(attemptId, "ACTUAL", "ok", usage, latency, attempt -> {
            long cost = Math.addExact(Math.multiplyExact(usage.inputTokens(), attempt.inputPrice()),
                    Math.multiplyExact(usage.outputTokens(), attempt.outputPrice()));
            if (cost > attempt.holdAmount()) {
                log.error("ALERT: attempt {} cost {} nano-dollars but only {} were held. Check the prices of {} on {}",
                        attemptId, cost, attempt.holdAmount(), attempt.model(), attempt.provider());
            }
            return cost;
        });
    }

    /** Output arrived but no usage: the maximum input cost plus the output bytes, never above the hold. */
    public boolean settleEstimated(UUID attemptId, long outputBytes, String outcome, Duration latency) {
        return settle(attemptId, "ESTIMATED", outcome, null, latency, attempt -> Math.min(attempt.holdAmount(),
                attempt.maxInputTokens() * attempt.inputPrice() + outputBytes * attempt.outputPrice()));
    }

    /** It may have been billed and we cannot tell: charge the full hold. */
    public boolean settleUnknown(UUID attemptId, String outcome, Duration latency) {
        return settle(attemptId, "UNKNOWN", outcome, null, latency, Attempt::holdAmount);
    }

    /** Nothing was billed: free the hold, with no ledger entry. */
    public boolean release(UUID attemptId, String outcome) {
        return retrying(attemptId, () -> transaction.execute(status -> {
            var attempt = finish(attemptId, "RELEASED", outcome);
            if (attempt == null) {
                return false;
            }
            moveMoney(attempt, 0);
            return true;
        }));
    }

    private boolean settle(UUID attemptId, String label, String outcome, Usage usage, Duration latency,
                           ToLongFunction<Attempt> cost) {
        return retrying(attemptId, () -> transaction.execute(status -> {
            var attempt = finish(attemptId, "SETTLED", outcome);
            if (attempt == null) {
                return false;
            }
            long amount = cost.applyAsLong(attempt);
            db.sql("""
                            INSERT INTO ledger (attempt_id, team_id, period, provider, model, input_tokens,
                                                output_tokens, amount, label, latency_ms)
                            VALUES (:attempt, :team, :period, :provider, :model, :input, :output, :amount, :label, :latency)
                            """)
                    .param("attempt", attemptId).param("team", attempt.teamId()).param("period", attempt.period())
                    .param("provider", attempt.provider()).param("model", attempt.model())
                    .param("input", usage == null ? null : usage.inputTokens())
                    .param("output", usage == null ? null : usage.outputTokens())
                    .param("amount", amount).param("label", label)
                    .param("latency", latency == null ? null : latency.toMillis()).update();
            moveMoney(attempt, amount);
            return true;
        }));
    }

    /** Claims the right to finish an attempt. Null means someone else already has. */
    private Attempt finish(UUID attemptId, String state, String outcome) {
        // Only a call that was sent can be charged. A hold can be released before or after sending.
        String from = state.equals("SETTLED") ? "state = 'IN_FLIGHT'" : "state IN ('HELD', 'IN_FLIGHT')";
        return db.sql("UPDATE attempts SET state = :state, outcome = :outcome, finished_at = now() WHERE id = :id AND "
                        + from + """
                         RETURNING team_id, period, provider, model, hold_amount, max_input_tokens, input_price,
                                   output_price
                        """)
                .param("state", state).param("outcome", outcome).param("id", attemptId)
                .query(Attempt.class).optional().orElse(null);
    }

    /** Always the last step, because it locks the row that all of a team's requests share. */
    private void moveMoney(Attempt attempt, long charge) {
        db.sql("""
                        UPDATE budgets SET held = held - :hold, spent = spent + :charge
                         WHERE team_id = :team AND period = :period
                        """)
                .param("hold", attempt.holdAmount()).param("charge", charge)
                .param("team", attempt.teamId()).param("period", attempt.period()).update();
    }

    /**
     * Tries once here, so the money is normally right before the app has its answer. If the database fails, the
     * app is not kept waiting for the retries. Repeating is safe, since only one try can claim the attempt.
     */
    private boolean retrying(UUID attemptId, BooleanSupplier update) {
        try {
            return update.getAsBoolean();
        } catch (DataAccessException | TransactionException e) {
            log.warn("Attempt {} not finished yet: {}", attemptId, e.getClass().getSimpleName());
            Thread.startVirtualThread(() -> retry(attemptId, update));
            return false;
        }
    }

    private static void retry(UUID attemptId, BooleanSupplier update) {
        for (int i = 1; i <= RETRIES; i++) {
            try {
                Thread.sleep(200L * i);
                update.getAsBoolean();
                return;
            } catch (DataAccessException | TransactionException e) {
                log.warn("Attempt {}: retry {} of {} failed", attemptId, i, RETRIES);
            } catch (InterruptedException e) {
                return;
            }
        }
        log.error("Attempt {} is left to the cleanup job", attemptId);
    }

    private static double seconds(Duration duration) {
        return duration.toMillis() / 1000.0;
    }
}
