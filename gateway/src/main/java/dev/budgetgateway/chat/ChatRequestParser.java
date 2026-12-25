package dev.budgetgateway.chat;

import dev.budgetgateway.config.GatewayProperties;
import dev.budgetgateway.provider.ModelCatalog;
import dev.budgetgateway.web.ApiException;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Accepts a fixed list of fields and rejects the rest. An unknown field could raise the cost past the hold
 * (n, tools, images), which would break the one promise.
 */
@Component
class ChatRequestParser {
    private static final Set<String> FIELDS = Set.of("model", "messages", "max_tokens", "stream", "stream_options",
            "temperature", "top_p", "stop", "seed", "presence_penalty", "frequency_penalty", "user", "n");
    private static final Set<String> ROLES = Set.of("system", "developer", "user", "assistant");

    private final JsonMapper json;
    private final ModelCatalog models;
    private final int defaultMaxTokens;

    ChatRequestParser(JsonMapper json, ModelCatalog models, GatewayProperties properties) {
        this.json = json;
        this.models = models;
        this.defaultMaxTokens = properties.defaultMaxTokens();
    }

    ChatRequest parse(byte[] bytes) {
        JsonNode root;
        try {
            root = json.readTree(bytes);
        } catch (JacksonException e) {
            throw ApiException.badRequest("The body is not valid JSON");
        }
        if (!(root instanceof ObjectNode body)) {
            throw ApiException.badRequest("The body must be a JSON object");
        }
        for (String field : body.propertyNames()) {
            check(FIELDS.contains(field), "Unsupported field: " + field);
        }
        check(body.path("model").isString(), "model is required");
        String model = body.path("model").stringValue();
        check(models.has(model), "Unknown model");
        check(!body.has("n") || isInt(body.path("n")) && body.path("n").intValue() == 1, "n must be 1");
        check(!body.has("stream") || body.path("stream").isBoolean(), "stream must be true or false");

        check(!body.has("stream_options")
                        || body.path("stream").asBoolean(false) && body.path("stream_options").isObject(),
                "stream_options must be an object and needs stream to be true");

        int maxTokens = defaultMaxTokens;
        if (body.has("max_tokens")) {
            JsonNode given = body.path("max_tokens");
            check(isInt(given) && given.intValue() > 0, "max_tokens must be a positive whole number");
            maxTokens = given.intValue();
        }
        return new ChatRequest(model, messages(body.path("messages")), maxTokens,
                body.path("stream").asBoolean(false), body);
    }

    private static List<ChatRequest.Message> messages(JsonNode array) {
        check(array.isArray() && !array.isEmpty(), "messages must be a non-empty list");
        List<ChatRequest.Message> messages = new ArrayList<>();
        for (JsonNode message : array) {
            check(message.isObject() && message.size() == 2 && message.path("role").isString()
                            && ROLES.contains(message.path("role").stringValue())
                            && message.path("content").isString(),
                    "Each message needs exactly a role and text content");
            messages.add(new ChatRequest.Message(message.path("role").stringValue(),
                    message.path("content").stringValue()));
        }
        return List.copyOf(messages);
    }

    private static boolean isInt(JsonNode node) {
        return node.isIntegralNumber() && node.canConvertToInt();
    }

    private static void check(boolean ok, String message) {
        if (!ok) {
            throw ApiException.badRequest(message);
        }
    }
}
