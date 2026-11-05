package com.safefare.fleet.notification;

import com.safefare.fleet.common.api.ApiResponse;
import com.safefare.fleet.common.error.ApiException;
import com.safefare.fleet.common.error.ErrorCode;
import com.safefare.fleet.common.persistence.Rows;
import com.safefare.fleet.common.persistence.Times;
import com.safefare.fleet.security.AuthPrincipal;
import com.safefare.fleet.security.CurrentUser;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.sql.Types;
import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * Device registration for push notifications (FCM / APNs / web push). Any signed-in user registers their own
 * devices. Sending is not wired yet: notifications are stored and read through /api/v1/notifications.
 */
@RestController
@RequestMapping("/api/v1/me/push-tokens")
public class PushTokenController {

    public record PushTokenRequest(@NotBlank @Pattern(regexp = "ANDROID|IOS|WEB") String platform,
                                   @NotBlank @Size(max = 500) String token,
                                   @Size(max = 10) String locale) {
    }

    public record TokenRef(@NotBlank @Size(max = 500) String token) {
    }

    public record PushTokenDto(long id, @Schema(allowableValues = {"ANDROID", "IOS", "WEB"}) String platform,
                               String token, String locale, boolean active, Instant lastSeenAt, Instant createdAt) {
    }

    private final NamedParameterJdbcTemplate jdbc;

    public PushTokenController(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @GetMapping
    @Transactional(readOnly = true)
    public ApiResponse<List<PushTokenDto>> list() {
        AuthPrincipal me = CurrentUser.get();
        return ApiResponse.list(jdbc.queryForList("""
                SELECT id, platform, token, locale, active, last_seen_at, created_at FROM dbo.push_tokens
                WHERE tenant_id = :tenantId AND user_id = :userId ORDER BY last_seen_at DESC
                """, Map.of("tenantId", me.tenantId(), "userId", me.userId())).stream().map(PushTokenController::dto).toList());
    }

    /**
     * Registers or refreshes a token. Idempotent; a token previously registered by another user (shared device,
     * new sign-in) moves to the caller.
     */
    @PostMapping
    @Transactional
    public ApiResponse<PushTokenDto> register(@Valid @RequestBody PushTokenRequest body) {
        AuthPrincipal me = CurrentUser.get();
        if (me.isPlatform()) {
            // Push tokens belong to a user of the tenant (composite FK); the Safe-Fare Admin is not one.
            throw new ApiException(ErrorCode.OPERATION_NOT_ALLOWED, "The Safe-Fare Admin cannot register push tokens");
        }
        MapSqlParameterSource p = new MapSqlParameterSource("tenantId", me.tenantId()).addValue("userId", me.userId())
                .addValue("platform", body.platform(), Types.VARCHAR).addValue("token", body.token().trim(), Types.VARCHAR)
                .addValue("locale", Rows.trimToNull(body.locale()), Types.VARCHAR)
                .addValue("now", Times.utc(Times.now()), Types.TIMESTAMP);
        int n = jdbc.update("""
                UPDATE dbo.push_tokens SET tenant_id = :tenantId, user_id = :userId, platform = :platform, locale = :locale,
                       active = 1, last_seen_at = :now
                WHERE token = :token
                """, p);
        if (n == 0) {
            jdbc.update("""
                    INSERT INTO dbo.push_tokens (tenant_id, user_id, platform, token, locale, last_seen_at)
                    VALUES (:tenantId, :userId, :platform, :token, :locale, :now)
                    """, p);
        }
        return ApiResponse.ok(jdbc.queryForList("""
                SELECT id, platform, token, locale, active, last_seen_at, created_at FROM dbo.push_tokens WHERE token = :token
                """, p).stream().map(PushTokenController::dto).findFirst().orElseThrow());
    }

    /** Unregisters one of the caller's tokens (call on sign-out). Unknown tokens are ignored. */
    @DeleteMapping
    @Transactional
    public ApiResponse<Void> unregister(@Valid @RequestBody TokenRef body) {
        AuthPrincipal me = CurrentUser.get();
        jdbc.update("DELETE FROM dbo.push_tokens WHERE tenant_id = :tenantId AND user_id = :userId AND token = :token",
                Map.of("tenantId", me.tenantId(), "userId", me.userId(), "token", body.token().trim()));
        return ApiResponse.ok(null);
    }

    private static PushTokenDto dto(Map<String, Object> r) {
        return new PushTokenDto(Rows.id(r, "id"), Rows.str(r, "platform"), Rows.str(r, "token"), Rows.str(r, "locale"),
                Boolean.TRUE.equals(Rows.bool(r, "active")), Rows.instant(r, "last_seen_at"), Rows.instant(r, "created_at"));
    }
}
