package com.safefare.fleet.security;

import com.safefare.fleet.common.error.ApiException;
import com.safefare.fleet.common.error.ErrorCode;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;

/** Access to the authenticated caller. Tenant scope for every query is taken from here. */
public final class CurrentUser {

    private CurrentUser() {
    }

    public static AuthPrincipal get() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth instanceof FleetAuthentication token) {
            return token.authPrincipal();
        }
        throw new ApiException(ErrorCode.UNAUTHENTICATED);
    }


    /** The caller's tenant (for the Safe-Fare Admin: the selected tenant, required). */
    public static long tenantId() {
        return get().tenantId();
    }
}
