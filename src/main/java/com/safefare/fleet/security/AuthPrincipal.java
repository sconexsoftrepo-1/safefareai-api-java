package com.safefare.fleet.security;

import com.safefare.fleet.common.error.ApiException;
import com.safefare.fleet.common.error.ErrorCode;

import java.util.Set;

/**
 * The authenticated caller, resolved on every request from the access token plus the current database state
 * (user status, role, tenant-specific role permissions). See {@link PermissionResolver}.
 *
 * <ul>
 *   <li>Tenant user: {@code homeTenantId} is the user's tenant and is the only tenant they can ever work in.</li>
 *   <li>Safe-Fare Admin (platform user): {@code homeTenantId} is null. With {@code X-Tenant-Id} (validated: must
 *       exist and be ACTIVE) it works in that tenant. Without it: a request about one record ({@code /xyz/{id}})
 *       works in that record's tenant; other reads see every tenant ({@link #ALL_TENANTS}); creates need a tenant.</li>
 * </ul>
 */
public final class AuthPrincipal {

    /**
     * Tenant id meaning "every tenant". Tenant-scoped queries are written {@code (:tenantId = 0 OR tenant_id = :tenantId)},
     * so 0 matches all rows; 0 is never a real tenant id (IDENTITY starts at 1), so a write with it fails on the FK.
     */
    public static final long ALL_TENANTS = 0L;

    static final String CLAIM_TENANT = "tid";
    static final String CLAIM_ROLE = "role";
    static final String CLAIM_PERMISSIONS = "perms";
    static final String CLAIM_PLATFORM = "platform";

    private final long userId;
    private final Long homeTenantId;
    private final Long selectedTenantId;
    private final boolean allTenants;
    private final long roleId;
    private final String roleCode;
    private final Set<String> permissions;

    public AuthPrincipal(long userId, Long homeTenantId, Long selectedTenantId, long roleId, String roleCode,
                         Set<String> permissions) {
        this(userId, homeTenantId, selectedTenantId, false, roleId, roleCode, permissions);
    }

    /** @param allTenants Safe-Fare Admin read without a tenant: queries cover every tenant. */
    public AuthPrincipal(long userId, Long homeTenantId, Long selectedTenantId, boolean allTenants, long roleId,
                         String roleCode, Set<String> permissions) {
        this.userId = userId;
        this.homeTenantId = homeTenantId;
        this.selectedTenantId = homeTenantId == null ? selectedTenantId : null;
        this.allTenants = homeTenantId == null && selectedTenantId == null && allTenants;
        this.roleId = roleId;
        this.roleCode = roleCode;
        this.permissions = Set.copyOf(permissions);
    }

    public long userId() {
        return userId;
    }

    /** True for the central Safe-Fare Admin (no tenant of its own). */
    public boolean isPlatform() {
        return homeTenantId == null;
    }

    /** The user's own tenant; null for the Safe-Fare Admin. */
    public Long homeTenantId() {
        return homeTenantId;
    }

    /**
     * The tenant every tenant-scoped query uses: the user's own tenant; for the Safe-Fare Admin the selected (or
     * record's) tenant, or {@link #ALL_TENANTS} for reads without a tenant. Throws TENANT_REQUIRED for a
     * Safe-Fare Admin write without a tenant.
     */
    public long tenantId() {
        Long tenant = tenantIdOrNull();
        if (tenant != null) {
            return tenant;
        }
        if (allTenants) {
            return ALL_TENANTS;
        }
        throw new ApiException(ErrorCode.TENANT_REQUIRED);
    }

    /** One real tenant, never {@link #ALL_TENANTS} (e.g. tenant-specific role permissions). */
    public long requireTenant() {
        Long tenant = tenantIdOrNull();
        if (tenant == null) {
            throw new ApiException(ErrorCode.TENANT_REQUIRED);
        }
        return tenant;
    }

    /** True when this request reads across every tenant (Safe-Fare Admin without a tenant). */
    public boolean isAllTenants() {
        return allTenants;
    }

    /** Like {@link #tenantId()} but null instead of an error (platform-level operations, audit). */
    public Long tenantIdOrNull() {
        return homeTenantId != null ? homeTenantId : selectedTenantId;
    }

    public long roleId() {
        return roleId;
    }

    public String roleCode() {
        return roleCode;
    }

    public Set<String> permissions() {
        return permissions;
    }

    public boolean has(String permission) {
        return permissions.contains(permission);
    }
}
