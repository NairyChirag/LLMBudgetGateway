package dev.budgetgateway.chat;

import dev.budgetgateway.budget.BudgetLedger;
import dev.budgetgateway.provider.ModelTarget;
import dev.budgetgateway.provider.ProviderClient;
import dev.budgetgateway.provider.ProviderException;
import dev.budgetgateway.provider.ProviderException.Kind;
import dev.budgetgateway.provider.ProviderStream;
import dev.budgetgateway.provider.Usage;
import dev.budgetgateway.web.ApiException;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Passes a provider's event stream on to the app, one event at a time, and settles it.
 *
 * <p>Until the first event nothing has reached the app, so a failure may be retried. After it, never.
 */
@Component
class StreamRelay {
    private static final String DONE = "[DONE]";
    private static final String TIMEOUT = "stream_timeout";

    private final AttemptRunner attempts;
    private final ProviderClient provider;
    private final BudgetLedger ledger;
    private final JsonMapper json;

    StreamRelay(AttemptRunner attempts, ProviderClient provider, BudgetLedger ledger, JsonMapper json) {
        this.attempts = attempts;
        this.provider = provider;
        this.ledger = ledger;
        this.json = json;
    }

    /** Streams one answer to the app. Returning normally means the app got all of it. */
    void relay(ChatContext context, HttpServletResponse response) {
        attempts.run(context, (attemptId, target) -> {
            relayOnce(context.chat(), attemptId, target, response);
            return null;
        });
    }

    private void relayOnce(ChatRequest chat, UUID attemptId, ModelTarget target, HttpServletResponse response)
            throws ProviderException {
        boolean appWantsUsage = chat.body().path("stream_options").path("include_usage").asBoolean(false);
        var body = chat.bodyFor(target.model());
        // Always ask, whatever the app chose: it is the only way to know the real cost.
        body.putObject("stream_options").put("include_usage", true);

        var seen = new Seen();
        String problem;
        try (ProviderStream stream = provider.stream(target, body)) {
            problem = copy(stream, seen, appWantsUsage, response);
            if (problem != null && !seen.started) {
                throw new ProviderException(stream.timedOut() ? Kind.TIMEOUT : Kind.LOST_REPLY, 0, stream.elapsed());
            }
            // Hang up before settling, so the provider stops working as soon as nobody is listening.
            stream.close();
            if (seen.usage != null) {
                ledger.settleActual(attemptId, seen.usage, stream.elapsed());
            } else if (TIMEOUT.equals(problem)) {
                // The provider may have written, and billed, far more than reached us.
                ledger.settleUnknown(attemptId, problem, stream.elapsed());
            } else {
                ledger.settleEstimated(attemptId, seen.outputBytes, problem == null ? "ok" : problem, stream.elapsed());
            }
        }
        if (problem != null) {
            endWithError(response, problem);
            throw new ApiException(502, problem, "The stream did not finish");
        }
    }

    /** What has arrived so far. */
    private static final class Seen {
        private boolean started;
        private boolean finishing;
        private long outputBytes;
        private Usage usage;
    }

    /** @return null if the whole stream reached the app, otherwise what went wrong */
    private String copy(ProviderStream stream, Seen seen, boolean appWantsUsage, HttpServletResponse response) {
        while (true) {
            String event;
            try {
                event = stream.nextEvent();
            } catch (IOException e) {
                return stream.timedOut() ? TIMEOUT : "stream_broken";
            }
            if (event == null) {
                return "stream_broken";
            }
            String data = data(event);
            if (data.isEmpty() && !seen.started) {
                // A keep-alive comment. Passing it on would rule out a retry for nothing.
                continue;
            }
            boolean onlyUsage = !data.isEmpty() && !data.equals(DONE) && inspect(data, seen);
            if (onlyUsage && !appWantsUsage) {
                continue;
            }
            try {
                if (!seen.started) {
                    response.setContentType("text/event-stream;charset=UTF-8");
                    response.setHeader("Cache-Control", "no-cache");
                    seen.started = true;
                }
                write(response, event + "\n");
            } catch (IOException e) {
                return "app_disconnected";
            }
            if (data.equals(DONE)) {
                return null;
            }
        }
    }

    private static String data(String event) {
        return event.lines().filter(line -> line.startsWith("data:")).map(line -> line.substring(5).strip())
                .collect(Collectors.joining("\n"));
    }

    /** Counts the output and picks up the usage. Returns true for the extra event that carries only usage. */
    private boolean inspect(String data, Seen seen) {
        JsonNode chunk;
        try {
            chunk = json.readTree(data);
        } catch (JacksonException e) {
            seen.outputBytes += bytes(data);
            return false;
        }
        JsonNode choices = chunk.path("choices");
        for (JsonNode choice : choices) {
            seen.outputBytes += textBytes(choice.path("delta"));
            seen.finishing |= choice.path("finish_reason").isString();
        }
        Usage usage = ProviderClient.usage(chunk);
        // Some providers report a running total. Only the final one is the real cost.
        if (usage != null && (choices.isEmpty() || seen.finishing)) {
            seen.usage = usage;
        }
        return usage != null && choices.isEmpty();
    }

    /** All text the model wrote, in whatever field the provider puts it. */
    private static long textBytes(JsonNode node) {
        if (node.isString()) {
            return bytes(node.stringValue());
        }
        long total = 0;
        for (var field : node.properties()) {
            total += field.getKey().equals("role") ? 0 : textBytes(field.getValue());
        }
        if (node.isArray()) {
            for (JsonNode item : node) {
                total += textBytes(item);
            }
        }
        return total;
    }

    private static long bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8).length;
    }

    /** The status line is long gone, so the app learns of the failure from an error event and a missing [DONE]. */
    private void endWithError(HttpServletResponse response, String code) {
        var event = json.createObjectNode();
        event.putObject("error").put("message", "The stream did not finish").put("code", code);
        try {
            write(response, "data: " + json.writeValueAsString(event) + "\n\n");
        } catch (IOException e) {
            // The app is gone, which may be why we are here.
        }
    }

    private static void write(HttpServletResponse response, String text) throws IOException {
        response.getOutputStream().write(text.getBytes(StandardCharsets.UTF_8));
        response.flushBuffer();
    }
}
