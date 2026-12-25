package dev.budgetgateway.chat;

import java.util.List;
import tools.jackson.databind.node.ObjectNode;

/**
 * A validated request.
 *
 * @param maxTokens always set, and always sent, so the provider enforces the ceiling the hold is based on
 */
public record ChatRequest(String model, List<Message> messages, int maxTokens, boolean stream, ObjectNode body) {

    public record Message(String role, String content) {
    }

    /** The JSON to send, with the provider's own name for the model. */
    public ObjectNode bodyFor(String providerModel) {
        return body.deepCopy().put("model", providerModel).put("max_tokens", maxTokens);
    }
}
