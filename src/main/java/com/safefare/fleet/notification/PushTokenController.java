package com.safefare.fleet.notification;

import com.safefare.fleet.common.api.ApiResponse;
import com.safefare.fleet.common.persistence.Rows;
import com.safefare.fleet.push.PushTokenRepository;
import com.safefare.fleet.push.PushTokenRepository.TokenRow;
import com.safefare.fleet.security.AuthPrincipal;
import com.safefare.fleet.security.CurrentUser;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.List;
import java.util.Locale;

/**
 * Device registration for push notifications (Firebase Cloud Messaging). The SafeFare Admin and Driver apps call
 * POST at every sign-in, app start and token refresh, and DELETE on sign-out. Alerts are pushed to Admin-app tokens,
 * a driver's notifications to Driver-app tokens (see com.safefare.fleet.push).
 */
@RestController
@RequestMapping("/api/v1/me/push-tokens")
public class PushTokenController {

    public record PushTokenRequest(@NotBlank @Pattern(regexp = "(?i)ANDROID|IOS|WEB") String platform,
                                   @NotBlank @Size(max = 4096) String token,
                                   @Size(max = 10) String locale) {
    }

    public record TokenRef(@NotBlank @Size(max = 4096) String token) {
    }

    public record PushTokenDto(long id, @Schema(allowableValues = {"ANDROID", "IOS", "WEB"}) String platform,
                               @Schema(description = "App that registered the token", allowableValues = {"ADMIN", "DRIVER"}) String app,
                               String token, String locale, boolean active, Instant lastSeenAt, Instant createdAt) {
    }

    private final PushTokenRepository tokens;

    public PushTokenController(PushTokenRepository tokens) {
        this.tokens = tokens;
    }

    @GetMapping
    @Transactional(readOnly = true)
    public ApiResponse<List<PushTokenDto>> list() {
        AuthPrincipal me = CurrentUser.get();
        if (me.isPlatform()) {
            return ApiResponse.list(List.of());
        }
        return ApiResponse.list(tokens.forUser(me.homeTenantId(), me.userId()).stream().map(PushTokenController::dto).toList());
    }

    /**
     * Registers or refreshes a token. Idempotent; a token previously registered by another user (shared device,
     * new sign-in) moves to the caller. The Safe-Fare Admin has no tenant and receives no pushes: the call succeeds
     * without storing anything (data null), so the app's sign-in flow is not interrupted.
     */
    @PostMapping
    @Transactional
    public ApiResponse<PushTokenDto> register(@Valid @RequestBody PushTokenRequest body) {
        AuthPrincipal me = CurrentUser.get();
        if (me.isPlatform()) {
            return ApiResponse.ok(null);
        }
        return ApiResponse.ok(dto(tokens.upsert(me.homeTenantId(), me.userId(), body.platform().toUpperCase(Locale.ROOT),
                body.token().trim(), Rows.trimToNull(body.locale()))));
    }

    /** Unregisters one of the caller's tokens (call on sign-out). Unknown tokens are ignored. */
    @DeleteMapping
    @Transactional
    public ApiResponse<Void> unregister(@Valid @RequestBody TokenRef body) {
        AuthPrincipal me = CurrentUser.get();
        if (!me.isPlatform()) {
            tokens.delete(me.homeTenantId(), me.userId(), body.token().trim());
        }
        return ApiResponse.ok(null);
    }

    private static PushTokenDto dto(TokenRow r) {
        return new PushTokenDto(r.id(), r.platform(), r.app(), r.token(), r.locale(), r.active(), r.lastSeenAt(),
                r.createdAt());
    }
}
