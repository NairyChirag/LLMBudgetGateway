package dev.budgetgateway.auth;

import dev.budgetgateway.web.ApiException;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

@Component
public class ApiKeys {
    private static final String BEARER = "Bearer ";
    private final SecureRandom random = new SecureRandom();
    private final JdbcClient db;

    ApiKeys(JdbcClient db) {
        this.db = db;
    }

    /** @param key the full key. This is the only time it exists outside the caller's hands. */
    public record NewKey(UUID id, UUID teamId, String prefix, String key) {
    }

    public Team authenticate(String authorization) {
        if (authorization == null || !authorization.startsWith(BEARER)) {
            throw unauthorized();
        }
        return db.sql("""
                        SELECT t.id, t.name, t.monthly_limit, t.requests_per_minute
                          FROM api_keys k JOIN teams t ON t.id = k.team_id
                         WHERE k.key_hash = :hash AND k.revoked_at IS NULL
                        """)
                .param("hash", hash(authorization.substring(BEARER.length()).trim()))
                .query(Team.class).optional().orElseThrow(ApiKeys::unauthorized);
    }

    public NewKey create(UUID teamId) {
        byte[] secret = new byte[32];
        random.nextBytes(secret);
        String key = "gw_" + Base64.getUrlEncoder().withoutPadding().encodeToString(secret);
        var created = new NewKey(UUID.randomUUID(), teamId, key.substring(0, 9), key);
        int rows = db.sql("""
                        INSERT INTO api_keys (id, team_id, key_hash, prefix)
                        SELECT :id, t.id, :hash, :prefix FROM teams t WHERE t.id = :team
                        """)
                .param("id", created.id()).param("hash", hash(key))
                .param("prefix", created.prefix()).param("team", teamId).update();
        if (rows == 0) {
            throw new ApiException(404, "team_not_found", "No such team");
        }
        return created;
    }

    /** Revoking a key twice is fine and keeps the first revocation time. */
    public void revoke(UUID id) {
        int rows = db.sql("UPDATE api_keys SET revoked_at = COALESCE(revoked_at, now()) WHERE id = :id")
                .param("id", id).update();
        if (rows == 0) {
            throw new ApiException(404, "key_not_found", "No such key");
        }
    }

    private static byte[] hash(String key) {
        return Hashes.sha256(key.getBytes(StandardCharsets.UTF_8));
    }

    private static ApiException unauthorized() {
        return new ApiException(401, "invalid_api_key", "Unknown or revoked API key");
    }
}
