package dev.budgetgateway.web;

import java.util.UUID;

/** An error the caller should see. {@code code} is stable, {@code message} is for people. */
public class ApiException extends RuntimeException {
    private final int status;
    private final String code;
    private UUID requestId;
    private Long retryAfterSeconds;

    public ApiException(int status, String code, String message) {
        super(message);
        this.status = status;
        this.code = code;
    }

    public static ApiException badRequest(String message) {
        return new ApiException(400, "invalid_request", message);
    }

    /** For the parts the spec reserves for hand-writing that do not exist yet. */
    public static ApiException notImplemented(String what) {
        return new ApiException(501, "not_implemented", what + " is not implemented yet");
    }

    public ApiException withRequestId(UUID id) {
        this.requestId = id;
        return this;
    }

    public ApiException withRetryAfter(long seconds) {
        this.retryAfterSeconds = seconds;
        return this;
    }

    public int status() {
        return status;
    }

    public String code() {
        return code;
    }

    public UUID requestId() {
        return requestId;
    }

    public Long retryAfterSeconds() {
        return retryAfterSeconds;
    }
}
