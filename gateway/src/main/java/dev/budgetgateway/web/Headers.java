package dev.budgetgateway.web;

public final class Headers {
    public static final String REQUEST_ID = "X-Request-Id";
    public static final String IDEMPOTENCY_KEY = "Idempotency-Key";
    public static final String REPLAYED = "Idempotent-Replayed";
    /** Time spent in the gateway itself, without waiting for providers or between retries. */
    public static final String OVERHEAD_MS = "X-Gateway-Overhead-Ms";

    private Headers() {
    }
}
