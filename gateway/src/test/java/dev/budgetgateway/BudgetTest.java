package dev.budgetgateway;

import static org.assertj.core.api.Assertions.assertThat;

import dev.budgetgateway.auth.Team;
import dev.budgetgateway.budget.BudgetLedger;
import dev.budgetgateway.budget.ExpiredHoldCleanup;
import dev.budgetgateway.chat.ChatRequest;
import dev.budgetgateway.fake.Behaviour;
import dev.budgetgateway.fake.Behaviour.Mode;
import dev.budgetgateway.provider.ModelTarget;
import dev.budgetgateway.provider.ProviderClient;
import dev.budgetgateway.provider.Usage;
import dev.budgetgateway.request.RequestStore;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.json.JsonMapper;

class BudgetTest extends BudgetSupport {
    @Autowired
    BudgetLedger budget;
    @Autowired
    ExpiredHoldCleanup cleanup;
    @Autowired
    RequestStore requests;

    @Test
    void t2_theRealCostIsChargedAndTheRestIsFreed() {
        var team = team();
        assertThat(chat(team, body("one-provider")).statusCode()).isEqualTo(200);
        assertThat(ledger(team)).containsExactly(new Entry("ACTUAL", REAL_COST, "model-a"));
        assertThat(held(team)).isZero();
    }

    @Test
    void tooLittleBudgetIs402AndNoProviderIsCalled() {
        var team = team(HOLD - 1, 100);
        assertThat(chat(team, body("one-provider")).statusCode()).isEqualTo(402);
        assertThat(A.calls()).isZero();
    }

    @Test
    void missingUsageIsEstimated() {
        A.behave(new Behaviour(Mode.OK, null, null, null, null, null, null, null, null, false));
        var team = team();
        chat(team, body("one-provider"));
        assertThat(ledger(team)).singleElement().satisfies(entry -> {
            assertThat(entry.label()).isEqualTo("ESTIMATED");
            assertThat(entry.amount()).isBetween(1L, HOLD);
        });
    }

    @Test
    void t4_aTimeoutChargesTheFullHold() {
        A.behave(Behaviour.of(Mode.HANG));
        var team = team();
        assertThat(chat(team, body("one-provider")).statusCode()).isEqualTo(504);
        assertThat(ledger(team)).containsExactly(new Entry("UNKNOWN", HOLD, "model-a"));
    }

    @Test
    void t6_failedAttemptsAreReleasedAndOnlyTheAnswerIsCharged() {
        A.behave(Behaviour.error(500));
        var team = team();
        assertThat(chat(team, body("two-providers")).statusCode()).isEqualTo(200);
        assertThat(attemptStates(team)).containsExactly("RELEASED", "RELEASED", "SETTLED");
        assertThat(ledger(team)).containsExactly(new Entry("ACTUAL", REAL_COST, "model-b"));
    }

    @Test
    void t7_twentyRepeatsAreChargedOnce() throws Exception {
        var team = team();
        for (var reply : atOnce(20, () -> chat(team, body("one-provider"), "Idempotency-Key", "k"))) {
            assertThat(reply.get().statusCode()).isIn(200, 409);
        }
        assertThat(A.calls()).isEqualTo(1);
        assertThat(ledger(team)).hasSize(1);
    }

    /** What a killed gateway leaves behind: one hold never sent, one in flight. */
    @Test
    void t5_expiredHoldsAreFinishedExactlyOnce() throws Exception {
        var team = team();
        UUID held = hold(team);
        UUID inFlight = hold(team);
        assertThat(budget.markInFlight(inFlight)).isTrue();

        cleanup.sweep();
        assertThat(held(team)).as("live holds are left alone").isEqualTo(2 * HOLD);

        Thread.sleep(Duration.ofMillis(3_200));
        for (var sweep : atOnce(4, () -> {
            cleanup.sweep();
            return true;
        })) {
            sweep.get();
        }
        assertThat(attemptStates(team)).containsExactlyInAnyOrder("RELEASED", "SETTLED");
        assertThat(ledger(team)).containsExactly(new Entry("UNKNOWN", HOLD, "model-a"));
        assertThat(held(team)).isZero();

        assertThat(budget.markInFlight(held)).as("too late to send").isFalse();
        assertThat(budget.settleActual(inFlight, new Usage(1, 1), Duration.ZERO)).as("already finished").isFalse();
        assertThat(ledger(team)).hasSize(1);
    }

    /** A gateway that died must not leave its idempotency key blocked for 24 hours. */
    @Test
    void abandonedRequestsAreFailedButLiveOnesAreNot() throws Exception {
        var team = team();
        requests.begin(team.id(), "dead", new byte[0], "one-provider", false);
        Thread.sleep(Duration.ofMillis(3_200));
        requests.begin(team.id(), "live", new byte[0], "one-provider", false);
        cleanup.sweep();
        assertThat(db.sql("SELECT state FROM requests WHERE team_id = :t ORDER BY idempotency_key")
                .param("t", team.id()).query(String.class).list()).containsExactly("FAILED", "RUNNING");
    }

    @Test
    void aCostAboveTheHoldIsStillRecordedInFull() {
        A.behave(new Behaviour(Mode.OK, null, null, null, null, null, null, 10, 1_000, true));
        var team = team();
        assertThat(chat(team, body("one-provider")).statusCode()).isEqualTo(200);
        assertThat(ledger(team)).containsExactly(new Entry("ACTUAL", 601_500, "model-a"));
    }

    /** Too many tokens to multiply by a price. The app must still get its answer, so this may not throw. */
    @Test
    void impossibleUsageChargesTheFullHold() {
        var team = team();
        UUID attempt = hold(team);
        budget.markInFlight(attempt);
        assertThat(budget.settleActual(attempt, new Usage(1, Long.MAX_VALUE), Duration.ZERO)).isTrue();
        assertThat(ledger(team)).containsExactly(new Entry("UNKNOWN", HOLD, "model-a"));
        assertThat(held(team)).isZero();
    }

    @Test
    void usageTooLargeToReadIsIgnored() {
        assertThat(ProviderClient.usage(JSON.readTree("""
                {"usage":{"prompt_tokens":1,"completion_tokens":99999999999999999999}}"""))).isNull();
    }

    /** The trigger makes the hold too old to send, as if the gateway had stalled right after placing it. */
    @Test
    void aHoldThatIsTooOldToSendIsReleasedAtOnce() {
        var team = team();
        db.sql("""
                CREATE FUNCTION age_hold() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN
                    IF NEW.team_id = '%s' THEN
                        NEW.expires_at = now() + interval '1 second';
                    END IF;
                    RETURN NEW;
                END $$""".formatted(team.id())).update();
        db.sql("CREATE TRIGGER age_hold BEFORE INSERT ON attempts FOR EACH ROW EXECUTE FUNCTION age_hold()").update();
        try {
            var refused = chat(team, body("one-provider"), "Idempotency-Key", "k");
            assertThat(refused.statusCode()).isEqualTo(503);
            assertThat(errorCode(refused)).isEqualTo("hold_expired");
            assertThat(attemptStates(team)).containsExactly("RELEASED");
            assertThat(held(team)).isZero();
            assertThat(A.calls()).isZero();
        } finally {
            db.sql("DROP TRIGGER age_hold ON attempts").update();
            db.sql("DROP FUNCTION age_hold").update();
        }
        assertThat(chat(team, body("one-provider"), "Idempotency-Key", "k").statusCode())
                .as("nothing was charged, so the key may be used again").isEqualTo(200);
    }

    /** The sequence keeps counting when a transaction rolls back, so exactly the first two tries fail. */
    @Test
    void settlingIsRetriedWhenTheDatabaseFails() {
        var team = team();
        db.sql("CREATE SEQUENCE tries").update();
        db.sql("""
                CREATE FUNCTION fail_twice() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN
                    IF NEW.team_id = '%s' AND nextval('tries') <= 2 THEN
                        RAISE EXCEPTION 'on purpose' USING ERRCODE = '40001';
                    END IF;
                    RETURN NEW;
                END $$""".formatted(team.id())).update();
        db.sql("CREATE TRIGGER fail_twice BEFORE INSERT ON ledger FOR EACH ROW EXECUTE FUNCTION fail_twice()").update();
        try {
            assertThat(chat(team, body("one-provider")).statusCode()).isEqualTo(200);
            assertThat(ledger(team)).as("the app did not wait for the retries").isEmpty();
            eventually(Duration.ofSeconds(5), "the retry", () -> !ledger(team).isEmpty());
            assertThat(ledger(team)).containsExactly(new Entry("ACTUAL", REAL_COST, "model-a"));
            assertThat(held(team)).isZero();
        } finally {
            db.sql("DROP TRIGGER fail_twice ON ledger").update();
            db.sql("DROP FUNCTION fail_twice").update();
            db.sql("DROP SEQUENCE tries").update();
        }
    }

    private UUID hold(TestTeam team) {
        var chat = new ChatRequest("one-provider", List.of(new ChatRequest.Message("user", "hello")), 100, false,
                JsonMapper.shared().createObjectNode());
        UUID request = requests.begin(team.id(), null, new byte[0], "one-provider", false).requestId();
        return budget.placeHold(request, new Team(team.id(), team.name(), 1_000_000_000L, 100), chat,
                new ModelTarget("fake-a", "model-a", 150, 600));
    }
}
