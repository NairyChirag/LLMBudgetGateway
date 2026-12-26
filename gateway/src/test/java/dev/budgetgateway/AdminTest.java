package dev.budgetgateway;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.LocalTime;
import java.time.ZoneOffset;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Teams, rate limit and the usage report. */
class AdminTest extends IntegrationTest {

    @Test
    void t8_the61stRequestInAMinuteIsRefused() throws Exception {
        var team = team(1_000_000_000L, 60);
        // The minute must not turn over half-way through.
        while (LocalTime.now(ZoneOffset.UTC).getSecond() > 45) {
            Thread.sleep(500);
        }
        // All at once, so that a slow machine does not run into the next minute.
        for (var reply : atOnce(60, () -> chat(team, body("one-provider")))) {
            assertThat(reply.get().statusCode()).isEqualTo(200);
        }
        var refused = chat(team, body("one-provider"));
        assertThat(refused.statusCode()).isEqualTo(429);
        assertThat(refused.headers().firstValueAsLong("Retry-After").orElse(0)).isBetween(1L, 60L);
        assertThat(A.calls()).isEqualTo(60);
    }

    @Test
    void limitsAreStoredAsExactNanos() {
        var created = json(admin("POST", "/admin/teams", """
                {"name":"%s","monthly_limit_usd":12345.123456789,"requests_per_minute":1}"""
                .formatted(UUID.randomUUID())));
        assertThat(created.path("monthly_limit").longValue()).isEqualTo(12_345_123_456_789L);
    }

    @ParameterizedTest
    @ValueSource(strings = {"-1", "0.0000000001", "99999999999999", "null"})
    void badLimitsAreRefused(String limit) {
        assertThat(admin("POST", "/admin/teams", """
                {"name":"x","monthly_limit_usd":%s,"requests_per_minute":1}""".formatted(limit)).statusCode())
                .isEqualTo(400);
    }

    @Test
    void unknownIdsAndDuplicateNames() {
        assertThat(admin("POST", "/admin/teams/" + UUID.randomUUID() + "/keys", "").statusCode()).isEqualTo(404);
        assertThat(admin("DELETE", "/admin/keys/" + UUID.randomUUID(), "").statusCode()).isEqualTo(404);
        assertThat(admin("POST", "/admin/teams", """
                {"name":"%s","monthly_limit_usd":1,"requests_per_minute":1}""".formatted(team().name()))
                .statusCode()).isEqualTo(409);
    }

    @Test
    void usageIsGroupedAndIncludesBothEndDays() {
        var team = team();
        charge(team, "m1", 100, "ACTUAL", "2020-03-01T00:00:00Z");
        charge(team, "m1", 200, "UNKNOWN", "2020-03-02T23:59:59Z");
        charge(team, "m2", 400, "ACTUAL", "2020-03-02T12:00:00Z");
        charge(team, "m2", 800, "ACTUAL", "2020-03-03T00:00:00Z");

        var rows = json(admin("GET", "/admin/usage?from=2020-03-01&to=2020-03-02&group_by=team,model,day", ""))
                .path("rows");
        assertThat(rows.size()).isEqualTo(3);
        assertThat(rows.path(1).path("day").stringValue()).isEqualTo("2020-03-02");
        assertThat(rows.path(1).path("uncertain_nanos").longValue()).isEqualTo(200);

        var total = json(admin("GET", "/admin/usage?from=2020-03-01&to=2020-03-02&group_by=team", ""))
                .path("rows").path(0);
        assertThat(total.path("team").stringValue()).isEqualTo(team.name());
        assertThat(total.path("amount_nanos").longValue()).isEqualTo(700);
        assertThat(total.path("amount_usd").stringValue()).isEqualTo("0.000000700");
        assertThat(total.path("input_tokens").longValue()).isEqualTo(30);
    }

    @ParameterizedTest
    @ValueSource(strings = {"from=2020-01-01&to=2020-01-02&group_by=name;drop", "from=2020-01-02&to=2020-01-01",
            "from=x&to=2020-01-01", "from=2020-01-01", "from=2020-01-01&to=%2B999999999-12-31",
            "from=2020-01-01&to=%2B300000-01-01", "from=-999999999-01-01&to=2020-01-01"})
    void badUsageQueriesAreRefused(String query) {
        assertThat(admin("GET", "/admin/usage?" + query, "").statusCode()).isEqualTo(400);
    }

    @Test
    void ledgerRowsCannotBeEditedOrDeleted() {
        var team = team();
        charge(team, "m", 1, "ACTUAL", "2019-01-01T00:00:00Z");
        assertThatThrownBy(() -> db.sql("UPDATE ledger SET amount = 0 WHERE team_id = :t").param("t", team.id())
                .update()).hasMessageContaining("never edited");
        assertThatThrownBy(() -> db.sql("DELETE FROM ledger WHERE team_id = :t").param("t", team.id())
                .update()).hasMessageContaining("never edited");
    }

    private void charge(TestTeam team, String model, long amount, String label, String at) {
        UUID request = UUID.randomUUID();
        UUID attempt = UUID.randomUUID();
        db.sql("""
                        WITH b AS (INSERT INTO budgets (team_id, period, limit_amount)
                                   VALUES (:t, '2020-03-01', 1000) ON CONFLICT DO NOTHING)
                        INSERT INTO requests (id, team_id, body_hash, model, streamed, state)
                        VALUES (:r, :t, '', :m, false, 'SUCCEEDED')
                        """).param("t", team.id()).param("r", request).param("m", model).update();
        db.sql("""
                        INSERT INTO attempts (id, request_id, team_id, period, provider, model, hold_amount, max_input_tokens,
                                              input_price, output_price, state, expires_at)
                        VALUES (:a, :r, :t, '2020-03-01', 'p', :m, 1000, 1, 1, 1, 'SETTLED', now())
                        """).param("a", attempt).param("r", request).param("t", team.id()).param("m", model).update();
        db.sql("""
                        INSERT INTO ledger (attempt_id, team_id, period, provider, model, input_tokens, output_tokens,
                                            amount, label, created_at)
                        VALUES (:a, :t, '2020-03-01', 'p', :m, 10, 5, :amount, :label, :at::timestamptz)
                        """).param("a", attempt).param("t", team.id()).param("m", model).param("amount", amount)
                .param("label", label).param("at", at).update();
    }
}
