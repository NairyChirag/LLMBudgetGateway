package dev.budgetgateway.budget;

import dev.budgetgateway.web.ApiException;
import org.springframework.stereotype.Component;

/**
 * TODO(Chirag): hand-written, spec section 4.6. Test: BudgetTest (T5).
 *
 * <p>Not scheduled yet. Once sweep() works, add {@code @Scheduled(fixedDelay = 30, timeUnit = SECONDS)}.
 */
@Component
public class ExpiredHoldCleanup {

    /** Finishes every expired hold: HELD is released, IN_FLIGHT is settled in full as UNKNOWN. */
    public void sweep() {
        throw ApiException.notImplemented("The cleanup job");
    }
}
