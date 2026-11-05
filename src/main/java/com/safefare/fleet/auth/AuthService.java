package com.safefare.fleet.auth;

import com.safefare.fleet.audit.AuditService;
import com.safefare.fleet.auth.AuthDtos.TokenResponse;
import com.safefare.fleet.common.error.ApiException;
import com.safefare.fleet.common.error.ErrorCode;
import com.safefare.fleet.common.persistence.Times;
import com.safefare.fleet.common.web.ClientInfo;
import com.safefare.fleet.menu.ScreenService;
import com.safefare.fleet.security.JwtTokenService;
import com.safefare.fleet.security.PermissionResolver;
import com.safefare.fleet.security.SecurityProperties;
import com.safefare.fleet.tenant.Tenant;
import com.safefare.fleet.tenant.TenantRepository;
import com.safefare.fleet.user.User;
import com.safefare.fleet.user.UserDtos;
import com.safefare.fleet.user.UserRepository;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * Login, refresh-token rotation and logout. A login without a tenant code is a platform login: only the
 * Safe-Fare Admin (tenant_id NULL) can match. Every failure returns the same generic error so that
 * callers cannot tell unknown users, wrong passwords, locked or disabled accounts apart.
 * Failure bookkeeping (lockout counters, reuse revocation) must survive the thrown error, hence
 * {@code noRollbackFor = ApiException.class}.
 */
@Service
public class AuthService {

    private static final SecureRandom RANDOM = new SecureRandom();

    private final TenantRepository tenants;
    private final UserRepository users;
    private final RefreshTokenRepository refreshTokens;
    private final PasswordEncoder passwordEncoder;
    private final JwtTokenService jwt;
    private final SecurityProperties properties;
    private final AuditService audit;
    private final PermissionResolver resolver;
    private final ScreenService screens;
    private final String dummyHash;

    public AuthService(TenantRepository tenants, UserRepository users, RefreshTokenRepository refreshTokens,
                       PasswordEncoder passwordEncoder, JwtTokenService jwt, SecurityProperties properties,
                       AuditService audit, PermissionResolver resolver, ScreenService screens) {
        this.tenants = tenants;
        this.users = users;
        this.refreshTokens = refreshTokens;
        this.passwordEncoder = passwordEncoder;
        this.jwt = jwt;
        this.properties = properties;
        this.audit = audit;
        this.resolver = resolver;
        this.screens = screens;
        this.dummyHash = passwordEncoder.encode(UUID.randomUUID().toString());
    }

    @Transactional(noRollbackFor = ApiException.class)
    public TokenResponse login(String tenantCode, String login, String password, ClientInfo client) {
        Instant now = Times.now();
        boolean platform = tenantCode == null || tenantCode.isBlank();
        Tenant tenant = platform ? null : tenants.findByCode(tenantCode.trim()).filter(Tenant::isActive).orElse(null);
        List<User> candidates = platform ? users.findPlatformForLogin(login.trim())
                : tenant == null ? List.of() : users.findForLogin(tenant.getId(), login.trim());
        User user = candidates.size() == 1 ? candidates.get(0) : null;

        if (user == null || user.getPasswordHash() == null) {
            passwordEncoder.matches(password, dummyHash); // equalize timing
            throw new ApiException(ErrorCode.INVALID_CREDENTIALS);
        }
        if (user.isLocked(now) || !User.ACTIVE.equals(user.getStatus())) {
            audit.record(user.getTenantId(), user.getId(), "LOGIN_REJECTED", "USER", user.getId(), null, null);
            throw new ApiException(ErrorCode.INVALID_CREDENTIALS);
        }
        if (!passwordEncoder.matches(password, user.getPasswordHash())) {
            user.recordFailedLogin(properties.maxFailedLogins(), now.plus(properties.lockDuration()));
            audit.record(user.getTenantId(), user.getId(), "LOGIN_FAILED", "USER", user.getId(), null, null);
            throw new ApiException(ErrorCode.INVALID_CREDENTIALS);
        }
        user.recordSuccessfulLogin(now);
        audit.record(user.getTenantId(), user.getId(), "LOGIN_SUCCESS", "USER", user.getId(), null, null);
        return issueTokens(user, tenant, now, client);
    }

    @Transactional(noRollbackFor = ApiException.class)
    public TokenResponse refresh(String presentedToken, ClientInfo client) {
        Instant now = Times.now();
        RefreshToken token = refreshTokens.findByTokenHash(sha256(presentedToken))
                .orElseThrow(() -> new ApiException(ErrorCode.INVALID_TOKEN));
        if (token.getRevokedAt() != null) {
            // Reuse of a rotated token: assume theft and end every session of this user.
            refreshTokens.revokeAll(token.getUserId(), null, now);
            audit.record(token.getTenantId(), token.getUserId(), "REFRESH_TOKEN_REUSE", "USER", token.getUserId(), null, null);
            throw new ApiException(ErrorCode.INVALID_TOKEN);
        }
        if (!token.isUsable(now)) {
            throw new ApiException(ErrorCode.INVALID_TOKEN);
        }
        User user = users.findActiveById(token.getUserId())
                .filter(u -> User.ACTIVE.equals(u.getStatus()) && Objects.equals(u.getTenantId(), token.getTenantId()))
                .orElseThrow(() -> new ApiException(ErrorCode.INVALID_TOKEN));
        Tenant tenant = null;
        if (!user.isPlatform()) {
            tenant = tenants.findById(user.getTenantId()).filter(Tenant::isActive)
                    .orElseThrow(() -> new ApiException(ErrorCode.INVALID_TOKEN));
        }
        token.revoke(now);
        return issueTokens(user, tenant, now, client);
    }

    @Transactional
    public void logout(String presentedToken, long userId) {
        refreshTokens.findByTokenHash(sha256(presentedToken))
                .filter(t -> t.getUserId() == userId)
                .ifPresent(t -> t.revoke(Times.now()));
    }

    /** Revokes every refresh token of a user, optionally keeping one session. */
    @Transactional
    public void revokeAll(long userId, UUID keepTokenId) {
        refreshTokens.revokeAll(userId, keepTokenId, Times.now());
    }

    /** Effective permissions of a user (tenant-specific for tenant users, platform set for the Safe-Fare Admin). */
    public Set<String> effectivePermissions(User user) {
        return user.isPlatform() ? resolver.platformPermissions()
                : resolver.tenantRolePermissions(user.getTenantId(), user.getRole().getId(), user.getRole().getCode());
    }

    private TokenResponse issueTokens(User user, Tenant tenant, Instant now, ClientInfo client) {
        String raw = randomToken();
        refreshTokens.save(new RefreshToken(user.getTenantId(), user.getId(), sha256(raw), now,
                now.plus(properties.refreshTokenTtl()), client.userAgent(), client.ipAddress()));
        Set<String> permissions = effectivePermissions(user);
        String access = jwt.issueAccessToken(user.getId(), user.getTenantId(), user.getRole().getCode(), permissions, now);
        return new TokenResponse(access, "Bearer", jwt.accessTokenTtlSeconds(), raw, jwt.refreshTokenTtlSeconds(),
                UserDtos.CurrentUserDto.of(user, tenant, permissions), screens.screensFor(permissions));
    }

    private static String randomToken() {
        byte[] bytes = new byte[48];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    static String sha256(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
