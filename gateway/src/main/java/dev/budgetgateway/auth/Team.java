package dev.budgetgateway.auth;

import java.util.UUID;

/** @param monthlyLimit nano-dollars */
public record Team(UUID id, String name, long monthlyLimit, int requestsPerMinute) {
}
