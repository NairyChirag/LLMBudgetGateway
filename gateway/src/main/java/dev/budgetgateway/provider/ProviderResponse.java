package dev.budgetgateway.provider;

import java.time.Duration;

/** @param usage null when the provider did not report it */
public record ProviderResponse(byte[] body, Usage usage, Duration latency) {
}
