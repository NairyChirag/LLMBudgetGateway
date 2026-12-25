package dev.budgetgateway.budget;

import dev.budgetgateway.auth.Team;
import dev.budgetgateway.chat.ChatRequest;
import dev.budgetgateway.provider.ModelTarget;
import dev.budgetgateway.provider.Usage;
import java.time.Duration;
import java.util.UUID;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/** M1's plain pass-through: checks and records nothing. Delete it once JdbcBudgetLedger works. */
@Component
@ConditionalOnProperty(name = "gateway.budget-enforced", havingValue = "false")
class PassThroughLedger implements BudgetLedger {

    PassThroughLedger() {
        LoggerFactory.getLogger(getClass()).warn("BUDGETS ARE NOT ENFORCED: gateway.budget-enforced is false");
    }

    @Override
    public UUID placeHold(UUID requestId, Team team, ChatRequest chat, ModelTarget target) {
        return UUID.randomUUID();
    }

    @Override
    public boolean markInFlight(UUID attemptId) {
        return true;
    }

    @Override
    public boolean settleActual(UUID attemptId, Usage usage, Duration latency) {
        return true;
    }

    @Override
    public boolean settleEstimated(UUID attemptId, long outputBytes, Duration latency) {
        return true;
    }

    @Override
    public boolean settleUnknown(UUID attemptId, String outcome, Duration latency) {
        return true;
    }

    @Override
    public boolean release(UUID attemptId, String outcome, Duration latency) {
        return true;
    }
}
