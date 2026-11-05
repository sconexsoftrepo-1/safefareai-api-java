package com.safefare.fleet.security;

import com.safefare.fleet.common.error.ErrorCode;
import com.safefare.fleet.security.PermissionResolver.UserAccess;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.core.convert.converter.Converter;
import org.springframework.security.authentication.AbstractAuthenticationToken;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.InvalidBearerTokenException;
import org.springframework.stereotype.Component;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Turns a signature-checked access token into the caller. Authorities come from the database on every request
 * (cached briefly, see {@link PermissionResolver}), so a disabled user, a changed role or a removed permission
 * stops working without waiting for the token to expire.
 *
 * Tenant context ({@value #TENANT_HEADER} header or {@code ?tenantId=} query parameter, same rules):
 * <ul>
 *   <li>Tenant user: optional; when present it must equal the user's own tenant, otherwise 403 TENANT_ACCESS_DENIED.
 *       The user's tenant always comes from the database, never from the request.</li>
 *   <li>Safe-Fare Admin with the header: works in that tenant; it must exist and be ACTIVE, otherwise 400
 *       INVALID_TENANT.</li>
 *   <li>Safe-Fare Admin without the header: a request about one record ({@code /resource/{id}...}) works in that
 *       record's tenant ({@link RecordTenantResolver}); any other read sees every tenant; a create gets
 *       TENANT_REQUIRED when it needs a tenant.</li>
 * </ul>
 */
@Component
public class FleetJwtAuthenticationConverter implements Converter<Jwt, AbstractAuthenticationToken> {

    public static final String TENANT_HEADER = "X-Tenant-Id";
    /** Query-parameter alternative to {@link #TENANT_HEADER}: {@code ?tenantId=<id>}. */
    public static final String TENANT_PARAM = "tenantId";
    /** Marker for a header and query parameter naming different tenants (never a valid id). */
    private static final String CONFLICTING = "\0conflict";
    /** POST endpoints that only read data (no record is created), allowed across all tenants. */
    private static final Set<String> READ_ONLY_POSTS = Set.of("/api/v1/assistant/ask", "/api/v1/dispatches/check");

    private final PermissionResolver resolver;
    private final RecordTenantResolver records;

    public FleetJwtAuthenticationConverter(PermissionResolver resolver, RecordTenantResolver records) {
        this.resolver = resolver;
        this.records = records;
    }

    @Override
    public AbstractAuthenticationToken convert(Jwt jwt) {
        long userId;
        try {
            userId = Long.parseLong(jwt.getSubject());
        } catch (NumberFormatException e) {
            throw new InvalidBearerTokenException("Invalid subject");
        }
        UserAccess user = resolver.user(userId).filter(UserAccess::active)
                .orElseThrow(() -> new InvalidBearerTokenException("User is not active"));
        Number claimTenant = jwt.getClaim(AuthPrincipal.CLAIM_TENANT);
        Long tokenTenant = claimTenant == null ? null : claimTenant.longValue();
        if (!Objects.equals(tokenTenant, user.tenantId())) {
            throw new InvalidBearerTokenException("Token tenant does not match the user");
        }
        if (user.tenantId() != null && !resolver.isTenantActive(user.tenantId())) {
            // The tenant was suspended or closed: its users' tokens stop working at once (not only at refresh).
            throw new InvalidBearerTokenException("Tenant is not active");
        }

        Set<String> permissions = resolver.effectivePermissions(user);
        Long selected = null;
        boolean allTenants = false;
        ErrorCode error = null;
        String message = null;
        HttpServletRequest request = request();
        String header = request == null ? null : requestedTenant(request);
        if (CONFLICTING.equals(header)) {
            error = ErrorCode.INVALID_TENANT;
            message = TENANT_HEADER + " and ?" + TENANT_PARAM + "= name different tenants";
        } else if ((header == null || header.isBlank()) && user.tenantId() == null && request != null) {
            boolean read = "GET".equals(request.getMethod())
                    || ("POST".equals(request.getMethod()) && READ_ONLY_POSTS.contains(request.getRequestURI()));
            RecordTenantResolver.Result record = records.resolve(request.getRequestURI());
            if (record.recordPath() && record.tenantId() != null) {
                selected = record.tenantId();
            } else if (record.recordPath() && !read) {
                error = ErrorCode.NOT_FOUND;
                message = ErrorCode.NOT_FOUND.defaultMessage();
            } else {
                allTenants = read;
            }
        } else if (header != null && !header.isBlank()) {
            Long requested = parse(header.trim());
            if (requested == null) {
                error = ErrorCode.INVALID_TENANT;
                message = TENANT_HEADER + " / ?" + TENANT_PARAM + "= must be a tenant id";
            } else if (user.tenantId() != null) {
                if (!requested.equals(user.tenantId())) {
                    error = ErrorCode.TENANT_ACCESS_DENIED;
                    message = ErrorCode.TENANT_ACCESS_DENIED.defaultMessage();
                }
            } else if (!resolver.isTenantActive(requested)) {
                error = ErrorCode.INVALID_TENANT;
                message = ErrorCode.INVALID_TENANT.defaultMessage();
            } else {
                selected = requested;
            }
        }

        AuthPrincipal principal = new AuthPrincipal(userId, user.tenantId(), selected, allTenants, user.roleId(),
                user.roleCode(), permissions);
        List<GrantedAuthority> authorities = permissions.stream()
                .<GrantedAuthority>map(SimpleGrantedAuthority::new).toList();
        return new FleetAuthentication(jwt, authorities, principal, error, message);
    }

    /**
     * The tenant the request names: the {@value #TENANT_HEADER} header or the {@value #TENANT_PARAM} query
     * parameter (sent by the frontend for the Safe-Fare Admin). Both are validated identically. Returns
     * {@link #CONFLICTING} when both are present with different values, null when neither is.
     */
    private static String requestedTenant(HttpServletRequest request) {
        String header = trimToNull(request.getHeader(TENANT_HEADER));
        String param = trimToNull(request.getParameter(TENANT_PARAM));
        if (header != null && param != null && !header.equals(param)) {
            return CONFLICTING;
        }
        return header != null ? header : param;
    }

    private static String trimToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    private static HttpServletRequest request() {
        if (RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attrs) {
            return attrs.getRequest();
        }
        return null;
    }

    private static Long parse(String value) {
        try {
            long id = Long.parseLong(value);
            return id > 0 ? id : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
