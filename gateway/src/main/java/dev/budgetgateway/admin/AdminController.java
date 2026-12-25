package dev.budgetgateway.admin;

import dev.budgetgateway.auth.ApiKeys;
import dev.budgetgateway.auth.Team;
import dev.budgetgateway.web.ApiException;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/admin")
class AdminController {
    private final JdbcClient db;
    private final ApiKeys apiKeys;
    private final UsageReport usageReport;

    AdminController(JdbcClient db, ApiKeys apiKeys, UsageReport usageReport) {
        this.db = db;
        this.apiKeys = apiKeys;
        this.usageReport = usageReport;
    }

    record NewTeam(String name, BigDecimal monthlyLimitUsd, Integer requestsPerMinute) {
    }

    @PostMapping("/teams")
    @ResponseStatus(HttpStatus.CREATED)
    Team createTeam(@RequestBody NewTeam body) {
        if (body.name() == null || body.name().isBlank()) {
            throw ApiException.badRequest("name is required");
        }
        if (body.requestsPerMinute() == null || body.requestsPerMinute() < 1) {
            throw ApiException.badRequest("requests_per_minute must be at least 1");
        }
        var team = new Team(UUID.randomUUID(), body.name().trim(), nanos(body.monthlyLimitUsd()),
                body.requestsPerMinute());
        try {
            db.sql("""
                            INSERT INTO teams (id, name, monthly_limit, requests_per_minute)
                            VALUES (:id, :name, :limit, :rpm)
                            """)
                    .param("id", team.id()).param("name", team.name())
                    .param("limit", team.monthlyLimit()).param("rpm", team.requestsPerMinute()).update();
        } catch (DuplicateKeyException e) {
            throw new ApiException(409, "team_exists", "A team with that name already exists");
        }
        return team;
    }

    @PostMapping("/teams/{id}/keys")
    @ResponseStatus(HttpStatus.CREATED)
    ApiKeys.NewKey createKey(@PathVariable UUID id) {
        return apiKeys.create(id);
    }

    @DeleteMapping("/keys/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void revokeKey(@PathVariable UUID id) {
        apiKeys.revoke(id);
    }

    /** Both dates are UTC days and both are included. */
    @GetMapping("/usage")
    Map<String, Object> usage(@RequestParam LocalDate from, @RequestParam LocalDate to,
                              @RequestParam(name = "group_by", defaultValue = "team") List<String> groupBy) {
        return Map.of("from", from, "to", to, "rows", usageReport.run(from, to, groupBy));
    }

    private static long nanos(BigDecimal usd) {
        try {
            if (usd != null && usd.signum() >= 0) {
                return usd.movePointRight(9).longValueExact();
            }
        } catch (ArithmeticException e) {
            // Too large, or finer than one nano-dollar.
        }
        throw ApiException.badRequest("monthly_limit_usd must be zero or more, with at most 9 decimals");
    }
}
