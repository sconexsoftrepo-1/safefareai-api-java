package com.safefare.fleet.security;

import org.springframework.boot.context.properties.ConfigurationProperties;

import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import java.time.Duration;
import java.util.Base64;

@ConfigurationProperties(prefix = "fleet.security")
public record SecurityProperties(String jwtSecret, String issuer, Duration accessTokenTtl, Duration refreshTokenTtl,
                                 int bcryptStrength, int maxFailedLogins, Duration lockDuration) {

    private static final int MIN_SECRET_BYTES = 32;

    /** Fails fast at startup when the secret is missing or too short for HS256. */
    public SecretKey secretKey() {
        if (jwtSecret == null || jwtSecret.isBlank()) {
            throw new IllegalStateException("FLEET_JWT_SECRET is not set");
        }
        byte[] bytes;
        try {
            bytes = Base64.getDecoder().decode(jwtSecret.trim());
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException("FLEET_JWT_SECRET must be Base64 encoded");
        }
        if (bytes.length < MIN_SECRET_BYTES) {
            throw new IllegalStateException("FLEET_JWT_SECRET must decode to at least 32 bytes");
        }
        return new SecretKeySpec(bytes, "HmacSHA256");
    }
}
