package dev.budgetgateway.chat;

import dev.budgetgateway.web.ApiException;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.stereotype.Component;

/**
 * TODO(Chirag): hand-written stream handling, spec sections 4.4 and 4.6. Tests: StreamTest (T3 and disconnects).
 *
 * <p>AttemptRunner already does holds, retries and fallback, and its Call contract covers streams: throw
 * ProviderException only before the first output, and settle the attempt yourself after that. Ask the provider
 * for usage with {@code stream_options.include_usage}, even when the app did not.
 */
@Component
class StreamRelay {

    /** Streams one answer to the app. Returning normally means the app got a complete stream. */
    void relay(ChatContext context, HttpServletResponse response) {
        throw ApiException.notImplemented("Streaming");
    }
}
