package dev.budgetgateway;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.springframework.test.context.TestPropertySource;

/**
 * Tests that wait for the hand-written parts. They are skipped by default. Run them with
 * {@code -DexcludedGroups=}, and remove the tag below once they pass.
 */
@Tag("handwritten")
@TestPropertySource(properties = "gateway.budget-enforced=true")
abstract class BudgetSupport extends IntegrationTest {

    record Entry(String label, long amount, String model) {
    }

    List<Entry> ledger(TestTeam team) {
        return db.sql("SELECT label, amount, model FROM ledger WHERE team_id = :t ORDER BY id")
                .param("t", team.id()).query(Entry.class).list();
    }

    List<String> attemptStates(TestTeam team) {
        return db.sql("SELECT state FROM attempts WHERE team_id = :t ORDER BY created_at")
                .param("t", team.id()).query(String.class).list();
    }

    long held(TestTeam team) {
        return db.sql("SELECT COALESCE(SUM(held), 0)::bigint FROM budgets WHERE team_id = :t")
                .param("t", team.id()).query(Long.class).single();
    }

    /** Spec section 7, "must always be true", for every team this month. */
    @AfterEach
    void theBooksBalance() {
        var broken = db.sql("""
                SELECT format('team %s: spent %s, held %s, limit %s', b.team_id, b.spent, b.held, b.limit_amount)
                  FROM budgets b
                 WHERE b.period = date_trunc('month', now() AT TIME ZONE 'UTC')::date
                   AND (b.spent <> (SELECT COALESCE(SUM(l.amount), 0) FROM ledger l
                                    WHERE l.team_id = b.team_id AND l.period = b.period)
                    OR b.held <> (SELECT COALESCE(SUM(a.hold_amount), 0) FROM attempts a
                                   WHERE a.team_id = b.team_id AND a.period = b.period
                                     AND a.state IN ('HELD', 'IN_FLIGHT'))
                    OR b.spent + b.held > b.limit_amount)
                """).query(String.class).list();
        assertThat(broken).isEmpty();
    }
}
