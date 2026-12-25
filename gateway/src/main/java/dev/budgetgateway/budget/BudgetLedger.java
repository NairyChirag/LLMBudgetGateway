package dev.budgetgateway.budget;

import dev.budgetgateway.auth.Team;
import dev.budgetgateway.chat.ChatRequest;
import dev.budgetgateway.provider.ModelTarget;
import dev.budgetgateway.provider.Usage;
import dev.budgetgateway.web.ApiException;
import java.time.Duration;
import java.util.UUID;

/**
 * Everything that moves money. Each method is one short transaction, and none of them may be open while a
 * provider call is running.
 *
 * <p>The finishing methods return false, and must leave the budget alone, when another process already
 * finished the attempt.
 */
public interface BudgetLedger {

    /**
     * Sets aside the maximum cost of one attempt (spec 4.2, 4.3) and records it as HELD.
     *
     * @return the new attempt's id
     * @throws ApiException 402 when the budget cannot cover it
     */
    UUID placeHold(UUID requestId, Team team, ChatRequest chat, ModelTarget target);

    /** HELD to IN_FLIGHT. False means the hold is gone and the provider must not be called. */
    boolean markInFlight(UUID attemptId);

    /** The provider reported usage: charge the real cost, ACTUAL. Alert if it is above the hold. */
    boolean settleActual(UUID attemptId, Usage usage, Duration latency);

    /** Output arrived but no usage: maximum input cost plus output bytes, never above the hold, ESTIMATED. */
    boolean settleEstimated(UUID attemptId, long outputBytes, Duration latency);

    /** It may have been billed and we cannot tell: charge the full hold, UNKNOWN. */
    boolean settleUnknown(UUID attemptId, String outcome, Duration latency);

    /** Nothing was billed: free the hold, with no ledger entry. */
    boolean release(UUID attemptId, String outcome, Duration latency);
}
