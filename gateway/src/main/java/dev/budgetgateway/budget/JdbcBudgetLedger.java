package dev.budgetgateway.budget;

import dev.budgetgateway.auth.Team;
import dev.budgetgateway.chat.ChatRequest;
import dev.budgetgateway.provider.ModelTarget;
import dev.budgetgateway.provider.Usage;
import dev.budgetgateway.web.ApiException;
import java.time.Duration;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * TODO(Chirag): hand-written, spec sections 4.1 to 4.5 and 4.7. Tests: NoOverspendTest (T1) and
 * BudgetTest (T2, T4, T6, T7). Until then every call answers 501, so nothing is ever sent unchecked.
 *
 * <p>Easy to miss: the budgets row does not exist on a team's first request of a month, and settling must be
 * retried 3 times if the database is down (section 5).
 */
@Component
@ConditionalOnProperty("gateway.budget-enforced")
class JdbcBudgetLedger implements BudgetLedger {

    @Override
    public UUID placeHold(UUID requestId, Team team, ChatRequest chat, ModelTarget target) {
        throw ApiException.notImplemented("Placing holds");
    }

    @Override
    public boolean markInFlight(UUID attemptId) {
        throw ApiException.notImplemented("Marking attempts in flight");
    }

    @Override
    public boolean settleActual(UUID attemptId, Usage usage, Duration latency) {
        throw ApiException.notImplemented("Settling");
    }

    @Override
    public boolean settleEstimated(UUID attemptId, long outputBytes, Duration latency) {
        throw ApiException.notImplemented("Settling");
    }

    @Override
    public boolean settleUnknown(UUID attemptId, String outcome, Duration latency) {
        throw ApiException.notImplemented("Settling");
    }

    @Override
    public boolean release(UUID attemptId, String outcome, Duration latency) {
        throw ApiException.notImplemented("Releasing holds");
    }
}
