package dev.budgetgateway.admin;

import dev.budgetgateway.web.ApiException;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

@Component
class UsageReport {
    /** Group name to SQL. Only these fixed strings ever reach the query. */
    private static final Map<String, String> COLUMNS = Map.of(
            "team", "t.name",
            "model", "l.model",
            "day", "(l.created_at AT TIME ZONE 'UTC')::date::text");

    private final JdbcClient db;

    UsageReport(JdbcClient db) {
        this.db = db;
    }

    List<Map<String, Object>> run(LocalDate from, LocalDate to, List<String> groupBy) {
        if (to.isBefore(from)) {
            throw ApiException.badRequest("to must not be before from");
        }
        // Dates far outside this do not fit in Postgres.
        if (from.getYear() < 1 || to.getYear() > 9999) {
            throw ApiException.badRequest("from and to must be in the years 1 to 9999");
        }
        var groups = new LinkedHashSet<>(groupBy);
        if (groups.isEmpty() || !COLUMNS.keySet().containsAll(groups)) {
            throw ApiException.badRequest("group_by accepts team, model and day");
        }
        String select = groups.stream().map(g -> COLUMNS.get(g) + " AS \"" + g + "\"")
                .collect(Collectors.joining(", "));
        String group = groups.stream().map(COLUMNS::get).collect(Collectors.joining(", "));
        // uncertain = charged without the provider confirming it (ESTIMATED or UNKNOWN).
        return db.sql("SELECT " + select + """
                        , COUNT(*) AS charges,
                          COALESCE(SUM(l.input_tokens), 0)::bigint AS input_tokens,
                          COALESCE(SUM(l.output_tokens), 0)::bigint AS output_tokens,
                          SUM(l.amount)::bigint AS amount,
                          COALESCE(SUM(l.amount) FILTER (WHERE l.label <> 'ACTUAL'), 0)::bigint AS uncertain
                     FROM ledger l JOIN teams t ON t.id = l.team_id
                    WHERE l.created_at >= :from AND l.created_at < :to
                    GROUP BY\s""" + group + " ORDER BY " + group)
                .param("from", from.atStartOfDay().atOffset(ZoneOffset.UTC))
                .param("to", to.plusDays(1).atStartOfDay().atOffset(ZoneOffset.UTC))
                .query((rs, n) -> {
                    Map<String, Object> row = new LinkedHashMap<>();
                    for (String g : groups) {
                        row.put(g, rs.getString(g));
                    }
                    row.put("charges", rs.getLong("charges"));
                    row.put("input_tokens", rs.getLong("input_tokens"));
                    row.put("output_tokens", rs.getLong("output_tokens"));
                    row.put("amount_nanos", rs.getLong("amount"));
                    row.put("amount_usd", BigDecimal.valueOf(rs.getLong("amount"), 9).toPlainString());
                    row.put("uncertain_nanos", rs.getLong("uncertain"));
                    return row;
                }).list();
    }
}
