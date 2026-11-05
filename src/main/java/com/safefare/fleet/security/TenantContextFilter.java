package com.safefare.fleet.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.safefare.fleet.common.error.ErrorResponses;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

/**
 * Rejects a request whose tenant context is invalid (another tenant for a tenant user, an unknown or inactive
 * tenant for the Safe-Fare Admin) before it reaches any controller. Registered in the security chain only.
 */
public class TenantContextFilter extends OncePerRequestFilter {

    private final ObjectMapper mapper;

    public TenantContextFilter(ObjectMapper mapper) {
        this.mapper = mapper;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        if (SecurityContextHolder.getContext().getAuthentication() instanceof FleetAuthentication auth
                && auth.tenantError() != null) {
            ErrorResponses.write(mapper, response, auth.tenantError(), auth.tenantErrorMessage());
            return;
        }
        chain.doFilter(request, response);
    }
}
