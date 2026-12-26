package dev.budgetgateway;

import static org.assertj.core.api.Assertions.assertThat;

import dev.budgetgateway.fake.Behaviour;

import java.io.IOException;
import java.net.http.HttpResponse;
import java.time.Duration;
import org.junit.jupiter.api.Test;

class StreamTest extends BudgetSupport {

    @Test
    void aStreamReachesTheAppAndIsChargedForReal() {
        var team = team();
        var reply = chat(team, streamBody("one-provider"));
        assertThat(reply.statusCode()).isEqualTo(200);
        assertThat(reply.headers().firstValue("Content-Type").orElse("")).startsWith("text/event-stream");
        assertThat(reply.body()).contains("word").contains("data: [DONE]");
        settled(team);
        assertThat(ledger(team)).containsExactly(new Entry("ACTUAL", REAL_COST, "model-a"));
    }

    @Test
    void usageIsOnlyPassedOnIfTheAppAskedForIt() {
        var team = team();
        assertThat(chat(team, streamBody("one-provider")).body()).doesNotContain("prompt_tokens");
        String asking = streamBody("one-provider").replace("\"stream\":true",
                "\"stream\":true,\"stream_options\":{\"include_usage\":true}");
        assertThat(chat(team, asking).body()).contains("prompt_tokens");
    }

    /** 21 input tokens x 150, plus 3 chunks of 5 bytes x 600. */
    @Test
    void t3_theEstimateIsInputPlusOutputBytes() {
        A.behave(Behaviour.cutAfter(3));
        var team = team();
        var reply = chat(team, streamBody("one-provider"));
        assertThat(reply.body()).contains("stream_broken").doesNotContain("[DONE]");
        settled(team);
        assertThat(ledger(team)).containsExactly(new Entry("ESTIMATED", 12_150, "model-a"));
    }

    @Test
    void t3_aBrokenStreamIsEstimatedAndNeverRetried() throws Exception {
        A.behave(Behaviour.cutAfter(3));
        var team = team();
        // How the app's own stream ends (an error event or a dropped connection) is left open.
        HTTP.sendAsync(chatRequest(team, streamBody("two-providers")).build(), HttpResponse.BodyHandlers.ofString())
                .handle((reply, error) -> null).get();
        settled(team);
        assertEstimated(team);
        assertThat(A.calls()).isEqualTo(1);
        assertThat(B.calls()).as("the app already has output").isZero();
    }

    @Test
    void anAppThatDisconnectsCancelsTheProviderCall() throws Exception {
        A.behave(Behaviour.slowStream(30, 50));
        var team = team();
        var reply = HTTP.send(chatRequest(team, streamBody("one-provider")).build(),
                HttpResponse.BodyHandlers.ofInputStream());
        assertThat(reply.body().read()).isPositive();
        reply.body().close();

        eventually(Duration.ofMillis(1_200), "the provider call to be cancelled", () -> A.disconnects() == 1);
        settled(team);
        assertEstimated(team);
    }

    @Test
    void aFailureBeforeAnyOutputFallsBack() {
        A.behave(Behaviour.error(500));
        var team = team();
        assertThat(chat(team, streamBody("two-providers")).body()).contains("data: [DONE]");
        assertThat(B.calls()).isEqualTo(1);
    }

    /** The deadline is 2 seconds in tests and this stream would take 5. */
    @Test
    void theDeadlineCoversTheWholeStream() throws IOException, InterruptedException {
        A.behave(Behaviour.slowStream(50, 100));
        var team = team();
        HTTP.sendAsync(chatRequest(team, streamBody("one-provider")).build(), HttpResponse.BodyHandlers.ofString())
                .handle((reply, error) -> null).join();
        settled(team);
        assertThat(ledger(team)).containsExactly(new Entry("UNKNOWN", HOLD, "model-a"));
        eventually(Duration.ofSeconds(1), "the provider call to be cancelled", () -> A.disconnects() == 1);
    }

    /** One chunk arrives, then the provider is silent when the 2 second deadline passes. */
    @Test
    void aStreamThatStallsIsCutOffAndChargedInFull() {
        A.behave(Behaviour.slowStream(5, 1_200));
        var team = team();
        var reply = chat(team, streamBody("one-provider"));
        assertThat(reply.body()).contains("word").contains("stream_timeout").doesNotContain("[DONE]");
        settled(team);
        assertThat(ledger(team)).containsExactly(new Entry("UNKNOWN", HOLD, "model-a"));
    }

    private void settled(TestTeam team) {
        eventually(Duration.ofSeconds(4), "the hold to be settled",
                () -> !ledger(team).isEmpty() && held(team) == 0);
    }

    private void assertEstimated(TestTeam team) {
        assertThat(ledger(team)).singleElement().satisfies(entry -> {
            assertThat(entry.label()).isEqualTo("ESTIMATED");
            assertThat(entry.amount()).isBetween(1L, HOLD);
        });
    }
}
