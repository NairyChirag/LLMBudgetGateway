package dev.budgetgateway.chat;

import dev.budgetgateway.auth.ApiKeys;
import dev.budgetgateway.auth.Hashes;
import dev.budgetgateway.auth.RateLimiter;
import dev.budgetgateway.auth.Team;
import dev.budgetgateway.budget.BudgetLedger;
import dev.budgetgateway.config.GatewayProperties;
import dev.budgetgateway.provider.ModelTarget;
import dev.budgetgateway.provider.ProviderClient;
import dev.budgetgateway.provider.ProviderException;
import dev.budgetgateway.provider.ProviderResponse;
import dev.budgetgateway.request.RequestStore;
import dev.budgetgateway.web.ApiException;
import dev.budgetgateway.web.Headers;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.transaction.TransactionException;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

/** The request flow of spec section 3, in order. */
@RestController
class ChatController {
    private static final Logger log = LoggerFactory.getLogger(ChatController.class);

    private final ApiKeys apiKeys;
    private final ChatRequestParser parser;
    private final RateLimiter rateLimiter;
    private final RequestStore requests;
    private final AttemptRunner attempts;
    private final ProviderClient provider;
    private final BudgetLedger ledger;
    private final StreamRelay streams;
    private final int maxBodyBytes;

    ChatController(ApiKeys apiKeys, ChatRequestParser parser, RateLimiter rateLimiter, RequestStore requests,
                   AttemptRunner attempts, ProviderClient provider, BudgetLedger ledger, StreamRelay streams,
                   GatewayProperties properties) {
        this.apiKeys = apiKeys;
        this.parser = parser;
        this.rateLimiter = rateLimiter;
        this.requests = requests;
        this.attempts = attempts;
        this.provider = provider;
        this.ledger = ledger;
        this.streams = streams;
        this.maxBodyBytes = properties.maxBodyBytes();
    }

    @PostMapping("/v1/chat/completions")
    void chat(HttpServletRequest request, HttpServletResponse response) throws IOException {
        long start = System.nanoTime();
        Team team = apiKeys.authenticate(request.getHeader("Authorization"));
        byte[] body = readBody(request);
        ChatRequest chat = parser.parse(body);
        String key = idempotencyKey(request);
        rateLimiter.check(team);
        var begun = requests.begin(team.id(), key, Hashes.sha256(body), chat.model(), chat.stream());
        response.setHeader(Headers.REQUEST_ID, begun.requestId().toString());
        if (begun.savedResponse() != null) {
            response.setHeader(Headers.REPLAYED, "true");
            writeJson(response, begun.savedResponse().getBytes(StandardCharsets.UTF_8));
            return;
        }

        var context = new ChatContext(begun.requestId(), team, chat);
        byte[] answer = null;
        try {
            if (chat.stream()) {
                streams.relay(context, response);
            } else {
                answer = attempts.run(context, (attemptId, target) -> complete(context, attemptId, target)).body();
            }
        } catch (RuntimeException e) {
            record(begun.requestId(), () -> requests.failed(begun.requestId(),
                    e instanceof ApiException api ? api.code() : e.getClass().getSimpleName()));
            throw e instanceof ApiException api ? api.withRequestId(begun.requestId()) : e;
        }
        String saved = key == null || answer == null ? null : new String(answer, StandardCharsets.UTF_8);
        record(begun.requestId(), () -> requests.succeeded(begun.requestId(), saved));
        if (answer != null) {
            long overhead = System.nanoTime() - start - context.waited().toNanos();
            response.setHeader(Headers.OVERHEAD_MS, BigDecimal.valueOf(overhead / 1000, 3).toPlainString());
            writeJson(response, answer);
        }
    }

    private ProviderResponse complete(ChatContext context, UUID attemptId,
                                      ModelTarget target)
            throws ProviderException {
        ProviderResponse reply;
        try {
            reply = provider.complete(target, context.chat().bodyFor(target.model()));
        } catch (ProviderException e) {
            context.waited(e.latency());
            throw e;
        }
        context.waited(reply.latency());
        record(attemptId, () -> {
            if (reply.usage() != null) {
                ledger.settleActual(attemptId, reply.usage(), reply.latency());
            } else {
                ledger.settleEstimated(attemptId, reply.body().length, reply.latency());
            }
        });
        return reply;
    }

    /** The answer is already paid for, so losing the database now must not take it away from the app. */
    private static void record(UUID id, Runnable update) {
        try {
            update.run();
        } catch (DataAccessException | TransactionException e) {
            log.error("Could not record the end of {}", id, e);
        }
    }

    private byte[] readBody(HttpServletRequest request) throws IOException {
        byte[] body = request.getInputStream().readNBytes(maxBodyBytes + 1);
        if (body.length > maxBodyBytes) {
            throw new ApiException(413, "body_too_large", "The body may be at most " + maxBodyBytes + " bytes");
        }
        return body;
    }

    private static String idempotencyKey(HttpServletRequest request) {
        String key = request.getHeader(Headers.IDEMPOTENCY_KEY);
        if (key != null && (key.isBlank() || key.length() > 255)) {
            throw ApiException.badRequest(Headers.IDEMPOTENCY_KEY + " must be 1 to 255 characters");
        }
        return key;
    }

    private static void writeJson(HttpServletResponse response, byte[] json) throws IOException {
        response.setContentType("application/json");
        response.setContentLength(json.length);
        response.getOutputStream().write(json);
    }
}
