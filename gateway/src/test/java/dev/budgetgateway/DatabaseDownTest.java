package dev.budgetgateway;

import static org.assertj.core.api.Assertions.assertThat;

import dev.budgetgateway.fake.Behaviour;
import dev.budgetgateway.fake.Behaviour.Mode;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** Has its own Postgres, because it stops it. */
@DirtiesContext
@TestPropertySource(properties = {"gateway.budget-enforced=false", "gateway.provider-deadline=30s",
        "gateway.hold-ttl=40s", "spring.datasource.hikari.connection-timeout=1000"})
class DatabaseDownTest extends TestSupport {
    private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17-alpine");

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        POSTGRES.start();
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
    }

    @Test
    void newRequestsGet503AndRunningOnesFinish() throws Exception {
        A.behave(Behaviour.of(Mode.GATE));
        var team = team();
        var running = atOnce(1, () -> chat(team, body("one-provider"))).getFirst();
        eventually(Duration.ofSeconds(5), "the provider call", () -> A.calls() == 1);

        POSTGRES.stop();
        assertThat(chat(team, body("one-provider")).statusCode()).isEqualTo(503);
        assertThat(A.calls()).as("nothing is spent without a budget check").isEqualTo(1);

        A.release();
        assertThat(running.get().statusCode()).isEqualTo(200);
    }
}
