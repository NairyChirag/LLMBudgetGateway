package dev.budgetgateway.chat;

import dev.budgetgateway.budget.BudgetLedger;
import dev.budgetgateway.config.GatewayProperties;
import dev.budgetgateway.provider.ModelCatalog;
import dev.budgetgateway.provider.ModelTarget;
import dev.budgetgateway.provider.ProviderException;
import dev.budgetgateway.provider.ProviderException.Kind;
import dev.budgetgateway.web.ApiException;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionException;

/** Retries and fallback (spec section 5). Every attempt gets its own hold. */
@Component
public class AttemptRunner {
    private static final Logger log = LoggerFactory.getLogger(AttemptRunner.class);
    private static final int TRIES_PER_PROVIDER = 2;

    private final ModelCatalog models;
    private final BudgetLedger ledger;
    private final GatewayProperties properties;

    AttemptRunner(ModelCatalog models, BudgetLedger ledger, GatewayProperties properties) {
        this.models = models;
        this.ledger = ledger;
        this.properties = properties;
    }

    /**
     * One provider call.
     *
     * <p>Return, or throw anything other than ProviderException, only after finishing the attempt yourself.
     * Throw ProviderException only while the app has received nothing: the attempt is then released or
     * settled here, and may be followed by another.
     */
    @FunctionalInterface
    public interface Call<T> {
        T run(UUID attemptId, ModelTarget target) throws ProviderException;
    }

    public <T> T run(ChatContext context, Call<T> call) {
        ProviderException last = null;
        for (ModelTarget target : models.targets(context.chat().model())) {
            for (int attempt = 1; attempt <= TRIES_PER_PROVIDER; attempt++) {
                if (attempt > 1) {
                    pause(context);
                }
                UUID attemptId = hold(context, target, last);
                try {
                    return call.run(attemptId, target);
                } catch (ProviderException e) {
                    last = e;
                    log.info("Request {}: {} failed with {}", context.requestId(), target.provider(), e.getMessage());
                    finish(attemptId, e);
                    if (e.kind() == Kind.REJECTED) {
                        throw toApiError(e);
                    }
                    if (!e.kind().retrySameProvider()) {
                        break;
                    }
                }
            }
        }
        throw toApiError(last);
    }

    private UUID hold(ChatContext context, ModelTarget target, ProviderException last) {
        UUID attemptId;
        try {
            attemptId = ledger.placeHold(context.requestId(), context.team(), context.chat(), target);
        } catch (ApiException e) {
            // 402 promises that no provider was called. If one was, report what it did instead.
            throw e.status() == 402 && last != null ? toApiError(last) : e;
        }
        if (!ledger.markInFlight(attemptId)) {
            throw new ApiException(503, "hold_expired", "The gateway was too slow to send this request");
        }
        return attemptId;
    }

    /** A failure to record is left to the cleanup job, which charges the full hold when it expires. */
    private void finish(UUID attemptId, ProviderException e) {
        try {
            if (e.kind().mayHaveBilled()) {
                ledger.settleUnknown(attemptId, e.getMessage(), e.latency());
            } else {
                ledger.release(attemptId, e.getMessage(), e.latency());
            }
        } catch (DataAccessException | TransactionException failure) {
            log.error("Attempt {} left to the cleanup job", attemptId, failure);
        }
    }

    private void pause(ChatContext context) {
        Duration delay = Duration.ofNanos(ThreadLocalRandom.current().nextLong(
                properties.retryDelayMin().toNanos(), properties.retryDelayMax().toNanos() + 1));
        try {
            Thread.sleep(delay);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ApiException(503, "shutting_down", "The gateway is stopping");
        }
        context.waited(delay);
    }

    private static ApiException toApiError(ProviderException e) {
        return switch (e.kind()) {
            case TIMEOUT -> new ApiException(504, "provider_timeout", "The provider did not answer in time");
            case REJECTED -> switch (e.status()) {
                case 400, 413, 422 -> new ApiException(400, "provider_rejected", "The provider rejected the request");
                // For example a bad provider key: our problem, not the app's.
                default -> new ApiException(502, "provider_rejected", "The provider rejected the gateway");
            };
            default -> new ApiException(502, "provider_failed", "No provider could answer");
        };
    }
}
