package dev.budgetgateway.provider;

/** One provider that can serve a model. Prices are nano-dollars per token. */
public record ModelTarget(String provider, String model, long inputPrice, long outputPrice) {
}
