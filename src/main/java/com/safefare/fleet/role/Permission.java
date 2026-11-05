package com.safefare.fleet.role;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

/**
 * Global permission catalog entry. TENANT codes can be assigned to roles per tenant; PLATFORM codes are held only
 * by the Safe-Fare Admin and can never be assigned to a role. Managed by the Safe-Fare Admin (permission.manage).
 */
@Entity
@Table(name = "permissions")
public class Permission {

    public static final String TENANT = "TENANT";
    public static final String PLATFORM = "PLATFORM";

    @Id
    @Column(length = 60)
    private String code;

    @Column(nullable = false, length = 200)
    private String description;

    @Column(nullable = false, length = 10)
    private String scope = TENANT;

    protected Permission() {
    }

    public Permission(String code, String description, String scope) {
        this.code = code;
        this.description = description;
        this.scope = scope;
    }

    public boolean isPlatform() {
        return PLATFORM.equals(scope);
    }

    public String getCode() { return code; }
    public String getDescription() { return description; }
    public void setDescription(String description) { this.description = description; }
    public String getScope() { return scope; }
    public void setScope(String scope) { this.scope = scope; }
}
