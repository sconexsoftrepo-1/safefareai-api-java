package com.safefare.fleet.security;

import com.safefare.fleet.common.error.ErrorCode;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;

import java.util.Collection;

/**
 * A validated bearer token plus the caller resolved from the database. When the request named a tenant the caller
 * may not use (X-Tenant-Id), {@code tenantError} is set and {@link TenantContextFilter} rejects the request before
 * any controller runs.
 */
public class FleetAuthentication extends JwtAuthenticationToken {

    private final transient AuthPrincipal authPrincipal;
    private final ErrorCode tenantError;
    private final String tenantErrorMessage;

    public FleetAuthentication(Jwt jwt, Collection<? extends GrantedAuthority> authorities, AuthPrincipal authPrincipal,
                               ErrorCode tenantError, String tenantErrorMessage) {
        super(jwt, authorities, jwt.getSubject());
        this.authPrincipal = authPrincipal;
        this.tenantError = tenantError;
        this.tenantErrorMessage = tenantErrorMessage;
    }

    public AuthPrincipal authPrincipal() {
        return authPrincipal;
    }

    public ErrorCode tenantError() {
        return tenantError;
    }

    public String tenantErrorMessage() {
        return tenantErrorMessage;
    }
}
