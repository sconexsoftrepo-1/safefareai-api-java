package com.safefare.fleet.security;

import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.Collection;
import java.util.List;

/** Issues short-lived HS256 access tokens. Refresh tokens are opaque and handled by AuthService. */
@Service
public class JwtTokenService {

    private final JwtEncoder encoder;
    private final SecurityProperties properties;

    public JwtTokenService(JwtEncoder encoder, SecurityProperties properties) {
        this.encoder = encoder;
        this.properties = properties;
    }

    /**
     * @param tenantId the user's tenant, or null for the Safe-Fare Admin (no "tid" claim, "platform": true).
     * @param permissions informational for the frontend; authorization always re-resolves them from the database.
     */
    public String issueAccessToken(long userId, Long tenantId, String roleCode, Collection<String> permissions,
                                   Instant now) {
        JwtClaimsSet.Builder builder = JwtClaimsSet.builder()
                .issuer(properties.issuer())
                .subject(Long.toString(userId))
                .issuedAt(now)
                .expiresAt(now.plus(properties.accessTokenTtl()))
                .claim(AuthPrincipal.CLAIM_ROLE, roleCode)
                .claim(AuthPrincipal.CLAIM_PLATFORM, tenantId == null)
                .claim(AuthPrincipal.CLAIM_PERMISSIONS, List.copyOf(new java.util.TreeSet<>(permissions)));
        if (tenantId != null) {
            builder.claim(AuthPrincipal.CLAIM_TENANT, tenantId);
        }
        JwtClaimsSet claims = builder.build();
        JwsHeader header = JwsHeader.with(MacAlgorithm.HS256).build();
        return encoder.encode(JwtEncoderParameters.from(header, claims)).getTokenValue();
    }

    public long accessTokenTtlSeconds() {
        return properties.accessTokenTtl().toSeconds();
    }

    public long refreshTokenTtlSeconds() {
        return properties.refreshTokenTtl().toSeconds();
    }
}
