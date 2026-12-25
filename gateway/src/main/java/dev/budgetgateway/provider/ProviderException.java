package dev.budgetgateway.provider;

import java.time.Duration;

/** A provider call that produced nothing usable, with no output passed to the app. */
public class ProviderException extends Exception {

    public enum Kind {
        /** Never reached the provider. */
        CONNECT_FAILED(true, false),
        RATE_LIMITED(true, false),
        SERVER_ERROR(true, false),
        /** Any other 4xx. Trying again would get the same answer. */
        REJECTED(false, false),
        /** Sent, but no complete reply before the deadline. */
        TIMEOUT(false, true),
        /** Sent, then the connection broke. We cannot tell whether it was billed. */
        LOST_REPLY(false, true);

        private final boolean retrySameProvider;
        private final boolean mayHaveBilled;

        Kind(boolean retrySameProvider, boolean mayHaveBilled) {
            this.retrySameProvider = retrySameProvider;
            this.mayHaveBilled = mayHaveBilled;
        }

        public boolean retrySameProvider() {
            return retrySameProvider;
        }

        public boolean mayHaveBilled() {
            return mayHaveBilled;
        }
    }

    private final Kind kind;
    private final int status;
    private final Duration latency;

    /** @param status the provider's HTTP status, or 0 if there was none */
    public ProviderException(Kind kind, int status, Duration latency) {
        super(kind + (status == 0 ? "" : " " + status));
        this.kind = kind;
        this.status = status;
        this.latency = latency;
    }

    public Kind kind() {
        return kind;
    }

    public int status() {
        return status;
    }

    public Duration latency() {
        return latency;
    }
}
