package com.safefare.fleet.role;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.util.Set;

/**
 * Global role definition, shared by every tenant (no tenant_id) and managed only by the Safe-Fare Admin.
 * Which permissions a role has is configured per tenant in role_permissions (tenant_id, role_id, permission_code);
 * see {@link RoleService} and {@link com.safefare.fleet.security.PermissionResolver}.
 */
@Entity
@Table(name = "roles")
public class Role {

    /** Full access within its tenant by protected policy (no stored assignments). */
    public static final String ADMIN = "ADMIN";
    /** Platform permission: list tenants and select one. Held only by the Safe-Fare Admin. */
    public static final String TENANT_ALL = "tenant.all";
    /** Seeded roles: cannot be deleted. */
    public static final Set<String> PROTECTED = Set.of(ADMIN, "MANAGER", "OPERATOR", "DRIVER", "DISPATCHER", "VIEWER");

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    @Column(name = "role_id")
    private Long id;

    @Column(nullable = false, length = 30)
    private String code;

    @Column(nullable = false, length = 200)
    private String description;

    protected Role() {
    }

    public Role(String code, String description) {
        this.code = code;
        this.description = description;
    }

    public boolean isProtected() {
        return PROTECTED.contains(code);
    }

    public boolean isAdmin() {
        return ADMIN.equals(code);
    }

    public Long getId() { return id; }
    public String getCode() { return code; }
    public String getDescription() { return description; }
    public void setDescription(String description) { this.description = description; }
}
