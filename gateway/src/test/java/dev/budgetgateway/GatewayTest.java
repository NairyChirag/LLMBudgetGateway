package dev.budgetgateway;

import static org.assertj.core.api.Assertions.assertThat;

import dev.budgetgateway.fake.Behaviour;
import dev.budgetgateway.fake.Behaviour.Mode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.context.TestPropertySource;

/** Pass-through, keys, validation, retries and fallback. Budgets are off here. */
@TestPropertySource(properties = "gateway.budget-enforced=false")
class GatewayTest extends IntegrationTest {

    @Test
    void m1_oneRequestGetsAnAnswer() {
        var reply = chat(team(), body("two-providers"));

        assertThat(reply.statusCode()).isEqualTo(200);
        assertThat(json(reply).path("choices").path(0).path("message").path("content").stringValue())
                .startsWith("word");
        assertThat(json(reply).path("model").stringValue()).isEqualTo("model-a");
        assertThat(reply.headers().firstValue("X-Request-Id")).isPresent();
        assertThat(reply.headers().firstValue("X-Gateway-Overhead-Ms")).isPresent();
    }

    @Test
    void unknownAndRevokedKeysAreRefused() {
        var team = team();
        assertThat(send(request("/v1/chat/completions").POST(java.net.http.HttpRequest.BodyPublishers.noBody()))
                .statusCode()).isEqualTo(401);
        assertThat(admin("DELETE", "/admin/keys/" + team.keyId(), "").statusCode()).isEqualTo(204);
        assertThat(chat(team, body("two-providers")).statusCode()).isEqualTo(401);
        assertThat(A.calls()).isZero();
    }

    @Test
    void onlyTheHashOfAKeyIsStored() {
        var team = team();
        byte[] stored = db.sql("SELECT key_hash FROM api_keys WHERE id = :id").param("id", team.keyId())
                .query(byte[].class).single();
        assertThat(stored).isEqualTo(dev.budgetgateway.auth.Hashes.sha256(team.key().getBytes()));
    }

    @Test
    void adminNeedsItsToken() {
        for (String path : new String[] {"/admin/teams", "/admin/teams/", "/admin//teams", "/admin/usage"}) {
            var reply = send(request(path).header("Authorization", "Bearer wrong")
                    .POST(java.net.http.HttpRequest.BodyPublishers.ofString("{}")));
            assertThat(reply.statusCode()).as(path).isIn(400, 401, 404, 405);
        }
        assertThat(send(request("/admin/teams").POST(java.net.http.HttpRequest.BodyPublishers.ofString("{}")))
                .statusCode()).isEqualTo(401);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "",
            "[]",
            "{not json",
            "{'messages':[{'role':'user','content':'x'}]}",
            "{'model':'nope','messages':[{'role':'user','content':'x'}]}",
            "{'model':'switched-off','messages':[{'role':'user','content':'x'}]}",
            "{'model':'one-provider','messages':[]}",
            "{'model':'one-provider','messages':[{'role':'user','content':[{'type':'image_url'}]}]}",
            "{'model':'one-provider','messages':[{'role':'tool','content':'x'}]}",
            "{'model':'one-provider','messages':[{'role':'user','content':'x','name':'uncounted'}]}",
            "{'model':'one-provider','n':5,'messages':[{'role':'user','content':'x'}]}",
            "{'model':'one-provider','tools':[],'messages':[{'role':'user','content':'x'}]}",
            "{'model':'one-provider','max_tokens':0,'messages':[{'role':'user','content':'x'}]}",
            "{'model':'one-provider','max_tokens':null,'messages':[{'role':'user','content':'x'}]}",
            "{'model':'one-provider','max_tokens':99999999999,'messages':[{'role':'user','content':'x'}]}"})
    void badInputIsRefusedWithoutCallingAProvider(String body) {
        assertThat(chat(team(), body.replace('\'', '"')).statusCode()).isEqualTo(400);
        assertThat(A.calls()).isZero();
    }

    @Test
    void hugeBodiesAreRefused() {
        assertThat(chat(team(), "x".repeat(1_100_000)).statusCode()).isEqualTo(413);
    }

    @Test
    void t6_fallsBackWhenTheFirstProviderFails() {
        A.behave(Behaviour.error(500));
        var reply = chat(team(), body("two-providers"));

        assertThat(reply.statusCode()).isEqualTo(200);
        assertThat(json(reply).path("model").stringValue()).isEqualTo("model-b");
        assertThat(A.calls()).as("one retry").isEqualTo(2);
        assertThat(B.calls()).isEqualTo(1);
    }

    @ParameterizedTest
    @ValueSource(ints = {429, 500, 503})
    void oneFailureIsRetriedOnTheSameProvider(int status) {
        A.behave(Behaviour.failFirst(1, status));
        var reply = chat(team(), body("two-providers"));

        assertThat(json(reply).path("model").stringValue()).isEqualTo("model-a");
        assertThat(A.calls()).isEqualTo(2);
        assertThat(B.calls()).isZero();
    }

    @Test
    void aFailedConnectionFallsBack() {
        assertThat(chat(team(), body("dead-first")).statusCode()).isEqualTo(200);
        assertThat(B.calls()).isEqualTo(1);
    }

    @Test
    void aTimeoutSkipsTheRetry() {
        A.behave(Behaviour.of(Mode.HANG));
        assertThat(chat(team(), body("two-providers")).statusCode()).isEqualTo(200);
        assertThat(A.calls()).isEqualTo(1);
        assertThat(B.calls()).isEqualTo(1);
    }

    @Test
    void theDeadlineCoversAReplyThatStallsOrBreaksPartWay() {
        A.behave(Behaviour.of(Mode.CUT));
        assertThat(chat(team(), body("one-provider")).statusCode()).isEqualTo(502);
        assertThat(A.calls()).as("it may have been billed, so no retry").isEqualTo(1);

        A.behave(Behaviour.of(Mode.HANG));
        assertThat(chat(team(), body("one-provider")).statusCode()).isEqualTo(504);
    }

    @Test
    void aRejectedRequestIsNotTriedAgain() {
        A.behave(Behaviour.error(400));
        assertThat(chat(team(), body("two-providers")).statusCode()).isEqualTo(400);
        assertThat(A.calls()).isEqualTo(1);
        assertThat(B.calls()).isZero();
    }

    @Test
    void failuresAreStillRecorded() {
        A.behave(Behaviour.error(500));
        var team = team();
        assertThat(chat(team, body("one-provider")).statusCode()).isEqualTo(502);
        assertThat(db.sql("SELECT state || ' ' || outcome FROM requests WHERE team_id = :t AND finished_at IS NOT NULL")
                .param("t", team.id()).query(String.class).single()).isEqualTo("FAILED provider_failed");
    }
}
