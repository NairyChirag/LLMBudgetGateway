package dev.budgetgateway;

import static org.assertj.core.api.Assertions.assertThat;

import dev.budgetgateway.fake.Behaviour;
import dev.budgetgateway.fake.Behaviour.Mode;
import dev.budgetgateway.request.RetentionJob;
import java.time.Duration;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;

@TestPropertySource(properties = "gateway.budget-enforced=false")
class IdempotencyTest extends IntegrationTest {
    private static final String KEY = "Idempotency-Key";
    @Autowired
    RetentionJob retention;

    @Test
    void t7_twentyRepeatsMakeOneProviderCall() throws Exception {
        A.behave(Behaviour.of(Mode.GATE));
        var team = team();
        var replies = atOnce(20, () -> chat(team, body("one-provider"), KEY, "k"));
        eventually(Duration.ofSeconds(10), "19 refusals", () -> replies.stream().filter(f -> f.isDone()).count() == 19);
        A.release();

        int ok = 0;
        for (var reply : replies) {
            ok += reply.get().statusCode() == 200 ? 1 : 0;
            assertThat(reply.get().statusCode()).isIn(200, 409);
        }
        assertThat(ok).isEqualTo(1);
        assertThat(A.calls()).isEqualTo(1);
    }

    @Test
    void aFinishedRequestReturnsTheSavedResponse() {
        var team = team();
        var first = chat(team, body("one-provider"), KEY, "k");
        var again = chat(team, body("one-provider"), KEY, "k");

        assertThat(again.statusCode()).isEqualTo(200);
        assertThat(again.body()).isEqualTo(first.body());
        assertThat(again.headers().firstValue("Idempotent-Replayed")).contains("true");
        assertThat(again.headers().firstValue("X-Request-Id")).isEqualTo(first.headers().firstValue("X-Request-Id"));
        assertThat(A.calls()).isEqualTo(1);
    }

    @Test
    void aDifferentBodyIsRefusedAndTeamsDoNotShareKeys() {
        var team = team();
        chat(team, body("one-provider"), KEY, "k");
        assertThat(chat(team, body("two-providers"), KEY, "k").statusCode()).isEqualTo(422);
        assertThat(chat(team(), body("two-providers"), KEY, "k").statusCode()).isEqualTo(200);
    }

    @Test
    void aFailureThatCostNothingMayRunAgain() {
        var team = team();
        A.behave(Behaviour.error(500));
        assertThat(chat(team, body("one-provider"), KEY, "k").statusCode()).isEqualTo(502);
        A.behave(Behaviour.of(Mode.OK));
        assertThat(chat(team, body("one-provider"), KEY, "k").statusCode()).isEqualTo(200);
    }

    @Test
    void aFailureThatWasChargedMayNot() {
        var team = team();
        A.behave(Behaviour.error(500));
        var first = chat(team, body("one-provider"), KEY, "k");
        String id = first.headers().firstValue("X-Request-Id").orElseThrow();
        db.sql("INSERT INTO budgets (team_id, period, limit_amount) VALUES (:t, '2026-01-01', 1)")
                .param("t", team.id()).update();
        db.sql("""
                        INSERT INTO attempts (id, request_id, team_id, period, provider, model, hold_amount, state, expires_at)
                        VALUES (:a, :r, :t, '2026-01-01', 'p', 'm', 1, 'SETTLED', now())
                        """)
                .param("a", UUID.randomUUID()).param("r", UUID.fromString(id)).param("t", team.id()).update();

        var again = chat(team, body("one-provider"), KEY, "k");
        assertThat(again.statusCode()).isEqualTo(409);
        assertThat(json(again).path("error").path("request_id").stringValue()).isEqualTo(id);
    }

    @Test
    void aFinishedStreamIsNotReplayed() {
        var team = team();
        chat(team, streamBody("one-provider"), KEY, "k");
        db.sql("UPDATE requests SET state = 'SUCCEEDED' WHERE team_id = :t").param("t", team.id()).update();
        var again = chat(team, streamBody("one-provider"), KEY, "k");
        assertThat(again.statusCode()).isEqualTo(409);
        assertThat(errorCode(again)).isEqualTo("stream_not_replayed");
    }

    @Test
    void keysAndResponsesAreKeptFor24Hours() {
        var team = team();
        chat(team, body("one-provider"), KEY, "k");
        age(team, 23);
        retention.run();
        assertThat(savedResponses(team)).isEqualTo(1);
        chat(team, body("one-provider"), KEY, "k");
        assertThat(A.calls()).isEqualTo(1);

        age(team, 2);
        chat(team, body("one-provider"), KEY, "k");
        assertThat(A.calls()).as("the key is forgotten even before the job runs").isEqualTo(2);
        age(team, 25);
        retention.run();
        assertThat(savedResponses(team)).isZero();
    }

    @Test
    void withoutAKeyTheResponseIsNotStored() {
        var team = team();
        chat(team, body("one-provider"));
        assertThat(savedResponses(team)).isZero();
    }

    private void age(TestTeam team, int hours) {
        db.sql("UPDATE requests SET created_at = created_at - make_interval(hours => :h) WHERE team_id = :t")
                .param("h", hours).param("t", team.id()).update();
    }

    private int savedResponses(TestTeam team) {
        return db.sql("SELECT count(saved_response) FROM requests WHERE team_id = :t").param("t", team.id())
                .query(Integer.class).single();
    }
}
