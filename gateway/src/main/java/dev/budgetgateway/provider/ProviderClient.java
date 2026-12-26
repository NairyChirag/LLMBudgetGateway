package dev.budgetgateway.provider;

import dev.budgetgateway.config.GatewayProperties;
import dev.budgetgateway.provider.ProviderException.Kind;
import java.net.ConnectException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import javax.net.ssl.SSLHandshakeException;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Talks to any OpenAI-compatible API. The fake providers and the real one all go through here. */
@Component
public class ProviderClient {
    private final GatewayProperties properties;
    private final JsonMapper json;
    private final HttpClient http;
    private final ScheduledThreadPoolExecutor timer = new ScheduledThreadPoolExecutor(1,
            Thread.ofPlatform().daemon().name("stream-deadlines").factory());

    ProviderClient(GatewayProperties properties, JsonMapper json) {
        this.properties = properties;
        this.json = json;
        this.timer.setRemoveOnCancelPolicy(true);
        this.http = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(properties.connectTimeout())
                .build();
    }

    /** One non-streaming call. The deadline covers everything, from connecting to the last byte. */
    public ProviderResponse complete(ModelTarget target, JsonNode body) throws ProviderException {
        long start = System.nanoTime();
        var response = send(target, body, HttpResponse.BodyHandlers.ofByteArray(), start);
        checkStatus(response.statusCode(), start);
        return new ProviderResponse(response.body(), usage(response.body()), since(start));
    }

    /** Opens a stream. The same total deadline keeps running until the stream is closed. */
    public ProviderStream stream(ModelTarget target, JsonNode body) throws ProviderException {
        long start = System.nanoTime();
        var response = send(target, body, HttpResponse.BodyHandlers.ofInputStream(), start);
        var stream = new ProviderStream(response.body(), start, properties.providerDeadline(), timer);
        try {
            checkStatus(response.statusCode(), start);
        } catch (ProviderException e) {
            stream.close();
            throw e;
        }
        return stream;
    }

    private <T> HttpResponse<T> send(ModelTarget target, JsonNode body, HttpResponse.BodyHandler<T> handler,
                                     long start) throws ProviderException {
        CompletableFuture<HttpResponse<T>> call = http.sendAsync(request(target, body), handler);
        try {
            return call.get(properties.providerDeadline().toNanos(), TimeUnit.NANOSECONDS);
        } catch (TimeoutException e) {
            call.cancel(true);
            throw new ProviderException(Kind.TIMEOUT, 0, since(start));
        } catch (InterruptedException e) {
            call.cancel(true);
            Thread.currentThread().interrupt();
            throw new ProviderException(Kind.LOST_REPLY, 0, since(start));
        } catch (ExecutionException e) {
            throw new ProviderException(neverConnected(e.getCause()) ? Kind.CONNECT_FAILED : Kind.LOST_REPLY,
                    0, since(start));
        }
    }

    private static void checkStatus(int status, long start) throws ProviderException {
        if (status / 100 != 2) {
            Kind kind = status == 429 ? Kind.RATE_LIMITED : status >= 500 ? Kind.SERVER_ERROR : Kind.REJECTED;
            throw new ProviderException(kind, status, since(start));
        }
    }

    private HttpRequest request(ModelTarget target, JsonNode body) {
        var provider = properties.providers().get(target.provider());
        var request = HttpRequest.newBuilder(URI.create(provider.baseUrl() + "/chat/completions"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(body)));
        if (provider.apiKey() != null && !provider.apiKey().isBlank()) {
            request.header("Authorization", "Bearer " + provider.apiKey());
        }
        return request.build();
    }

    private Usage usage(byte[] body) {
        try {
            return usage(json.readTree(body));
        } catch (JacksonException e) {
            return null;
        }
    }

    /** The usage in a reply or stream event, or null if there is none that makes sense. */
    public static Usage usage(JsonNode reply) {
        JsonNode input = reply.path("usage").path("prompt_tokens");
        JsonNode output = reply.path("usage").path("completion_tokens");
        if (input.isIntegralNumber() && output.isIntegralNumber()
                && input.canConvertToLong() && output.canConvertToLong()
                && input.longValue() >= 0 && output.longValue() >= 0) {
            return new Usage(input.longValue(), output.longValue());
        }
        return null;
    }

    private static boolean neverConnected(Throwable cause) {
        return cause instanceof ConnectException || cause instanceof HttpConnectTimeoutException
                || cause instanceof SSLHandshakeException;
    }

    private static Duration since(long start) {
        return Duration.ofNanos(System.nanoTime() - start);
    }
}
