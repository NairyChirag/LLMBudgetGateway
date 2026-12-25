package dev.budgetgateway.fake;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** An OpenAI-shaped chat endpoint that misbehaves on request. Runs on its own or inside a test. */
public final class FakeProvider implements AutoCloseable {

    static {
        // Without this, Nagle plus delayed ACK adds ~40 ms to small replies and ruins latency measurements.
        System.setProperty("sun.net.httpserver.nodelay", "true");
    }

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String WORD = "word ";

    private final HttpServer server;
    private final AtomicInteger calls = new AtomicInteger();
    private final AtomicInteger disconnects = new AtomicInteger();
    private volatile Behaviour behaviour = Behaviour.of(Behaviour.Mode.OK);
    private volatile CountDownLatch gate = new CountDownLatch(1);

    public FakeProvider(int port) throws IOException {
        server = HttpServer.create(new InetSocketAddress(port), 1024);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/v1/chat/completions", this::chat);
        server.createContext("/control/release", exchange -> {
            release();
            sendJson(exchange, 200, stats());
        });
        server.createContext("/control", this::control);
        server.createContext("/stats", exchange -> sendJson(exchange, 200, stats()));
        server.start();
    }

    public static void main(String[] args) throws IOException {
        int port = Integer.parseInt(System.getenv().getOrDefault("PORT", "9100"));
        new FakeProvider(port);
        System.out.println("Fake provider listening on " + port);
    }

    public String baseUrl() {
        return "http://localhost:" + server.getAddress().getPort() + "/v1";
    }

    /** Sets the behaviour, zeroes the counters and lets go of any call still waiting. */
    public synchronized void behave(Behaviour next) {
        gate.countDown();
        gate = new CountDownLatch(1);
        calls.set(0);
        disconnects.set(0);
        behaviour = next;
    }

    /** Lets every gated call answer. */
    public void release() {
        gate.countDown();
    }

    public int calls() {
        return calls.get();
    }

    /** Streams the caller hung up on. Only noticed when the next chunk is written. */
    public int disconnects() {
        return disconnects.get();
    }

    @Override
    public void close() {
        gate.countDown();
        server.stop(0);
    }

    private Map<String, Integer> stats() {
        return Map.of("calls", calls.get(), "disconnects", disconnects.get());
    }

    private void control(HttpExchange exchange) throws IOException {
        try {
            behave(JSON.readValue(exchange.getRequestBody().readAllBytes(), Behaviour.class));
            sendJson(exchange, 200, behaviour);
        } catch (JacksonException e) {
            sendJson(exchange, 400, Map.of("error", "not a valid behaviour"));
        }
    }

    private void chat(HttpExchange exchange) throws IOException {
        Behaviour now = behaviour;
        CountDownLatch myGate = gate;
        int call = calls.incrementAndGet();
        JsonNode request = JSON.readTree(exchange.getRequestBody().readAllBytes());

        pause(now.delayMs());
        if (now.mode() == Behaviour.Mode.HANG || now.mode() == Behaviour.Mode.GATE) {
            await(myGate);
        }
        if (now.mode() == Behaviour.Mode.HANG) {
            throw new IOException("hung up without answering");
        }
        if (call <= now.failFirst() || now.mode() == Behaviour.Mode.ERROR) {
            sendJson(exchange, now.status(),
                    Map.of("error", Map.of("message", "fake failure", "type", "fake_error")));
        } else if (request.path("stream").asBoolean(false)) {
            stream(exchange, request, now);
        } else {
            answer(exchange, request, now);
        }
    }

    private void answer(HttpExchange exchange, JsonNode request, Behaviour now) throws IOException {
        var reply = JSON.createObjectNode();
        reply.put("id", "chatcmpl-fake").put("object", "chat.completion").put("created", 0)
                .put("model", request.path("model").asString(""));
        var choice = reply.putArray("choices").addObject();
        choice.put("index", 0).put("finish_reason", "stop");
        choice.putObject("message").put("role", "assistant").put("content", WORD.repeat(now.chunks()));
        if (now.reportUsage()) {
            putUsage(reply, now);
        }
        byte[] bytes = JSON.writeValueAsBytes(reply);
        if (now.mode() == Behaviour.Mode.CUT) {
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes, 0, bytes.length / 2);
            exchange.getResponseBody().flush();
            throw new IOException("cut on purpose");
        }
        send(exchange, 200, bytes);
    }

    private void stream(HttpExchange exchange, JsonNode request, Behaviour now) throws IOException {
        exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
        exchange.sendResponseHeaders(200, 0);
        OutputStream out = exchange.getResponseBody();
        for (int i = 0; i < now.chunks(); i++) {
            if (now.mode() == Behaviour.Mode.CUT && i == now.cutAfterChunks()) {
                // Throwing makes HttpServer drop the socket. close() would end the stream cleanly.
                throw new IOException("cut on purpose");
            }
            pause(now.chunkDelayMs());
            var chunk = chunk(request);
            var choice = chunk.putArray("choices").addObject();
            choice.put("index", 0).putNull("finish_reason");
            choice.putObject("delta").put("content", WORD);
            event(out, JSON.writeValueAsString(chunk));
        }
        var last = chunk(request);
        var choice = last.putArray("choices").addObject();
        choice.put("index", 0).put("finish_reason", "stop");
        choice.putObject("delta");
        event(out, JSON.writeValueAsString(last));
        if (now.reportUsage() && request.path("stream_options").path("include_usage").asBoolean(false)) {
            var usage = chunk(request);
            usage.putArray("choices");
            putUsage(usage, now);
            event(out, JSON.writeValueAsString(usage));
        }
        event(out, "[DONE]");
        out.close();
    }

    private static tools.jackson.databind.node.ObjectNode chunk(JsonNode request) {
        return JSON.createObjectNode().put("id", "chatcmpl-fake").put("object", "chat.completion.chunk")
                .put("created", 0).put("model", request.path("model").asString(""));
    }

    private static void putUsage(tools.jackson.databind.node.ObjectNode node, Behaviour now) {
        node.putObject("usage").put("prompt_tokens", now.promptTokens())
                .put("completion_tokens", now.completionTokens())
                .put("total_tokens", now.promptTokens() + now.completionTokens());
    }

    private void event(OutputStream out, String data) throws IOException {
        try {
            out.write(("data: " + data + "\n\n").getBytes(StandardCharsets.UTF_8));
            out.flush();
        } catch (IOException e) {
            disconnects.incrementAndGet();
            throw e;
        }
    }

    private static void sendJson(HttpExchange exchange, int status, Object body) throws IOException {
        send(exchange, status, JSON.writeValueAsBytes(body));
    }

    private static void send(HttpExchange exchange, int status, byte[] bytes) throws IOException {
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    private static void pause(int millis) {
        if (millis > 0) {
            await(new CountDownLatch(1), millis);
        }
    }

    private static void await(CountDownLatch latch) {
        await(latch, TimeUnit.MINUTES.toMillis(10));
    }

    private static void await(CountDownLatch latch, long millis) {
        try {
            latch.await(millis, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
