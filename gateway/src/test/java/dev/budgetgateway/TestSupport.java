package dev.budgetgateway;

import static org.assertj.core.api.Assertions.assertThat;

import dev.budgetgateway.fake.Behaviour;
import dev.budgetgateway.fake.FakeProvider;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Starts the gateway against two fake providers. Subclasses supply the database. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
abstract class TestSupport {
    static final FakeProvider A = start();
    static final FakeProvider B = start();
    static final JsonMapper JSON = JsonMapper.builder().build();
    static final HttpClient HTTP = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();

    /** The one message below is 5 bytes: (5 + 16) x 150 + 100 x 600. */
    static final long HOLD = 63_150;
    /** The fake reports 10 tokens in and 5 out: 10 x 150 + 5 x 600. */
    static final long REAL_COST = 4_500;

    @Value("${local.server.port}")
    int port;
    @Autowired
    JdbcClient db;

    record TestTeam(UUID id, String name, String key, UUID keyId) {
    }

    @DynamicPropertySource
    static void providers(DynamicPropertyRegistry registry) {
        registry.add("gateway.providers.fake-a.base-url", A::baseUrl);
        registry.add("gateway.providers.fake-b.base-url", B::baseUrl);
    }

    @BeforeEach
    void healthyProviders() {
        A.behave(Behaviour.of(Behaviour.Mode.OK));
        B.behave(Behaviour.of(Behaviour.Mode.OK));
    }

    static String body(String model) {
        return """
                {"model":"%s","max_tokens":100,"messages":[{"role":"user","content":"hello"}]}""".formatted(model);
    }

    static String streamBody(String model) {
        return body(model).replace("\"max_tokens\"", "\"stream\":true,\"max_tokens\"");
    }

    TestTeam team() {
        return team(1_000_000_000L, 100_000);
    }

    TestTeam team(long limitNanos, int perMinute) {
        String name = "team-" + UUID.randomUUID();
        String limit = java.math.BigDecimal.valueOf(limitNanos, 9).toPlainString();
        var team = json(admin("POST", "/admin/teams", """
                {"name":"%s","monthly_limit_usd":%s,"requests_per_minute":%d}""".formatted(name, limit, perMinute)));
        UUID id = UUID.fromString(team.path("id").stringValue());
        var key = json(admin("POST", "/admin/teams/" + id + "/keys", ""));
        return new TestTeam(id, name, key.path("key").stringValue(),
                UUID.fromString(key.path("id").stringValue()));
    }

    HttpResponse<String> admin(String method, String path, String body) {
        return send(request(path).header("Authorization", "Bearer test-admin")
                .method(method, HttpRequest.BodyPublishers.ofString(body)));
    }

    HttpResponse<String> chat(TestTeam team, String body, String... headers) {
        return send(chatRequest(team, body, headers));
    }

    HttpRequest.Builder chatRequest(TestTeam team, String body, String... headers) {
        var request = request("/v1/chat/completions").header("Authorization", "Bearer " + team.key())
                .POST(HttpRequest.BodyPublishers.ofString(body));
        if (headers.length > 0) {
            request.headers(headers);
        }
        return request;
    }

    HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .header("Content-Type", "application/json").timeout(Duration.ofSeconds(60));
    }

    static HttpResponse<String> send(HttpRequest.Builder request) {
        try {
            return HTTP.send(request.build(), HttpResponse.BodyHandlers.ofString());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    static JsonNode json(HttpResponse<String> response) {
        return JSON.readTree(response.body());
    }

    static String errorCode(HttpResponse<String> response) {
        return json(response).path("error").path("code").asString("");
    }

    static <T> List<Future<T>> atOnce(int times, Callable<T> task) {
        List<Future<T>> results = new ArrayList<>();
        var pool = Executors.newVirtualThreadPerTaskExecutor();
        for (int i = 0; i < times; i++) {
            results.add(pool.submit(task));
        }
        pool.shutdown();
        return results;
    }

    static void eventually(Duration limit, String what, BooleanSupplier condition) {
        long end = System.nanoTime() + limit.toNanos();
        while (!condition.getAsBoolean()) {
            assertThat(System.nanoTime()).as("gave up waiting: " + what).isLessThan(end);
            try {
                Thread.sleep(20);
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
        }
    }

    private static FakeProvider start() {
        try {
            return new FakeProvider(0);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
