package dev.budgetgateway;

import static org.assertj.core.api.Assertions.assertThat;

import dev.budgetgateway.fake.Behaviour;
import dev.budgetgateway.fake.Behaviour.Mode;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;

/** Longer deadlines than the other tests, so no call times out while 500 are being decided. */
@TestPropertySource(properties = {"gateway.provider-deadline=40s", "gateway.hold-ttl=50s"})
class NoOverspendTest extends BudgetSupport {

    @Test
    void t1_fiveHundredAtOnceNeverOverspend() throws Exception {
        A.behave(Behaviour.of(Mode.GATE));
        var team = team(50 * HOLD, 100_000);
        var replies = atOnce(500, () -> chat(team, body("one-provider")));

        // Nothing is answered until all are decided, so no freed hold can let a 51st request in.
        eventually(Duration.ofSeconds(30), "450 refusals and 50 calls",
                () -> replies.stream().filter(f -> f.isDone()).count() == 450 && A.calls() == 50);
        assertThat(held(team)).isEqualTo(50 * HOLD);
        A.release();

        int allowed = 0;
        int refused = 0;
        for (var reply : replies) {
            allowed += reply.get().statusCode() == 200 ? 1 : 0;
            refused += reply.get().statusCode() == 402 ? 1 : 0;
        }
        assertThat(allowed).isEqualTo(50);
        assertThat(refused).isEqualTo(450);
        assertThat(A.calls()).isEqualTo(50);
        assertThat(held(team)).isZero();
        assertThat(ledger(team)).hasSize(50);
    }
}
