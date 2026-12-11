package com.safefare.fleet.push;

import com.safefare.fleet.common.persistence.Rows;
import com.safefare.fleet.common.persistence.Times;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Types;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Map;

/**
 * dbo.push_tokens: FCM registration tokens of the mobile apps. A token is unique (by its SHA-256, column token_hash)
 * and belongs to the user who registered it last.
 */
@Repository
public class PushTokenRepository {

    public static final String APP_ADMIN = "ADMIN";
    public static final String APP_DRIVER = "DRIVER";

    /** One device token to send to. */
    public record Target(long id, long userId, String platform, String token, String locale) {
    }

    public record TokenRow(long id, String platform, String app, String token, String locale, boolean active,
                           Instant lastSeenAt, Instant createdAt) {
    }

    /** Matches a row by its token through the unique token_hash index. */
    private static final String BY_TOKEN =
            " token_hash = CAST(HASHBYTES('SHA2_256', CAST(:token AS varchar(4096))) AS binary(32)) AND token = :token";

    private static final String COLUMNS = "SELECT id, platform, app, token, locale, active, last_seen_at, created_at FROM dbo.push_tokens";

    private final NamedParameterJdbcTemplate jdbc;

    public PushTokenRepository(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public List<TokenRow> forUser(long tenantId, long userId) {
        return jdbc.queryForList(COLUMNS + " WHERE tenant_id = :tenantId AND user_id = :userId ORDER BY last_seen_at DESC",
                Map.of("tenantId", tenantId, "userId", userId)).stream().map(PushTokenRepository::row).toList();
    }

    /**
     * Inserts the token or moves it to the caller (shared device, new sign-in) and refreshes it. Idempotent. The app
     * is DRIVER for users with role DRIVER or linked to a driver, otherwise ADMIN.
     */
    public TokenRow upsert(long tenantId, long userId, String platform, String token, String locale) {
        MapSqlParameterSource p = new MapSqlParameterSource("tenantId", tenantId).addValue("userId", userId)
                .addValue("platform", platform, Types.VARCHAR).addValue("token", token, Types.VARCHAR)
                .addValue("locale", locale, Types.VARCHAR)
                .addValue("now", Times.utc(Times.now()), Types.TIMESTAMP);
        String app = jdbc.queryForObject("""
                SELECT CASE WHEN EXISTS (SELECT 1 FROM dbo.users u JOIN dbo.roles r ON r.role_id = u.role_id
                                         WHERE u.id = :userId AND r.code = 'DRIVER')
                              OR EXISTS (SELECT 1 FROM dbo.drivers d
                                         WHERE d.tenant_id = :tenantId AND d.user_id = :userId AND d.deleted_at IS NULL)
                            THEN 'DRIVER' ELSE 'ADMIN' END
                """, p, String.class);
        p.addValue("app", app, Types.VARCHAR);
        if (update(p) == 0) {
            try {
                jdbc.update("""
                        INSERT INTO dbo.push_tokens (tenant_id, user_id, platform, app, token, locale, last_seen_at, created_at)
                        VALUES (:tenantId, :userId, :platform, :app, :token, :locale, :now, :now)
                        """, p);
            } catch (DuplicateKeyException raced) {
                // The same token was inserted concurrently (app start and token refresh at once).
                update(p);
            }
        }
        return jdbc.queryForList(COLUMNS + " WHERE" + BY_TOKEN, p).stream().map(PushTokenRepository::row)
                .findFirst().orElseThrow();
    }

    private int update(MapSqlParameterSource p) {
        return jdbc.update("""
                UPDATE dbo.push_tokens SET tenant_id = :tenantId, user_id = :userId, platform = :platform, app = :app,
                       locale = :locale, active = 1, last_seen_at = :now
                WHERE""" + BY_TOKEN, p);
    }

    /** Deletes one of the user's tokens; @return rows deleted (0 when unknown or another user's). */
    public int delete(long tenantId, long userId, String token) {
        return jdbc.update("DELETE FROM dbo.push_tokens WHERE tenant_id = :tenantId AND user_id = :userId AND" + BY_TOKEN,
                new MapSqlParameterSource("tenantId", tenantId).addValue("userId", userId)
                        .addValue("token", token, Types.VARCHAR));
    }

    /** Active tokens of the given users of the tenant, registered by {@code app}. */
    public List<Target> targets(long tenantId, Collection<Long> userIds, String app) {
        if (userIds.isEmpty()) {
            return List.of();
        }
        return jdbc.queryForList("""
                SELECT id, user_id, platform, token, locale FROM dbo.push_tokens
                WHERE tenant_id = :tenantId AND user_id IN (:userIds) AND active = 1 AND app = :app
                ORDER BY id
                """, new MapSqlParameterSource("tenantId", tenantId).addValue("userIds", userIds)
                .addValue("app", app, Types.VARCHAR)).stream()
                .map(r -> new Target(Rows.id(r, "id"), Rows.id(r, "user_id"), Rows.str(r, "platform"),
                        Rows.str(r, "token"), Rows.str(r, "locale"))).toList();
    }

    /** Removes tokens FCM reported as no longer valid. */
    public void deleteByIds(Collection<Long> ids) {
        if (!ids.isEmpty()) {
            jdbc.update("DELETE FROM dbo.push_tokens WHERE id IN (:ids)", Map.of("ids", ids));
        }
    }

    private static TokenRow row(Map<String, Object> r) {
        return new TokenRow(Rows.id(r, "id"), Rows.str(r, "platform"), Rows.str(r, "app"), Rows.str(r, "token"),
                Rows.str(r, "locale"), Boolean.TRUE.equals(Rows.bool(r, "active")), Rows.instant(r, "last_seen_at"),
                Rows.instant(r, "created_at"));
    }
}
