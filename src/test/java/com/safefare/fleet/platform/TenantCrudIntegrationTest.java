package com.safefare.fleet.platform;

import com.fasterxml.jackson.databind.JsonNode;
import com.safefare.fleet.support.RbacTestSupport;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Tenant create / read / update / close by the Safe-Fare Admin (/api/v1/platform/tenants). */
class TenantCrudIntegrationTest extends RbacTestSupport {

    private static final String TENANTS = "/api/v1/platform/tenants";

    @Test
    void safeFareAdminCreatesReadsUpdatesAndClosesATenant() throws Exception {
        PlatformSession p = platform();

        Map<String, Object> create = new HashMap<>();
        create.put("code", "it-crud-01");
        create.put("name", "IT Crud Transport");
        create.put("timezone", "Asia/Kolkata");
        JsonNode created = body(call("POST", TENANTS, p.token(), null, create)
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.code").value("IT-CRUD-01"))
                .andExpect(jsonPath("$.data.status").value("ACTIVE"))
                .andExpect(jsonPath("$.data.timezone").value("Asia/Kolkata"))
                .andExpect(jsonPath("$.data.s3Prefix").value("safefare/it-crud-01/"))
                .andExpect(jsonPath("$.data.users").value(0)));
        long id = created.at("/data/id").asLong();

        // Default role permissions: DRIVER gets every driver-app code of the catalog (24 since V22), nothing else.
        long driverAppCodes = count("""
                SELECT COUNT(*) FROM dbo.permissions WHERE scope = 'TENANT'
                  AND (code IN ('driver.app', 'own.data.read') OR code LIKE 'driver.app.%')""");
        assertThat(driverAppCodes).isGreaterThanOrEqualTo(17);
        assertThat(count("""
                SELECT COUNT(*) FROM dbo.role_permissions rp JOIN dbo.roles r ON r.role_id = rp.role_id
                WHERE rp.tenant_id = ? AND r.code = 'DRIVER' AND (rp.permission_code IN ('driver.app', 'own.data.read') OR rp.permission_code LIKE 'driver.app.%')""",
                id)).isEqualTo(driverAppCodes);
        assertThat(count("SELECT COUNT(*) FROM dbo.role_permissions WHERE tenant_id = ?", id)).isEqualTo(driverAppCodes);
        assertThat(count("SELECT COUNT(*) FROM dbo.audit_log WHERE tenant_id = ? AND actor_user_id = ? AND action = 'TENANT_CREATE'",
                id, p.user().getId())).isEqualTo(1);

        // Same code again (any case) is a conflict.
        create.put("code", "IT-CRUD-01");
        call("POST", TENANTS, p.token(), null, create)
                .andExpect(status().isConflict()).andExpect(jsonPath("$.extend.errorCode").value("TENANT_CODE_TAKEN"));

        get_(TENANTS + "/" + id, p.token()).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.name").value("IT Crud Transport"));
        get_(TENANTS + "/999999999", p.token()).andExpect(status().isNotFound());

        // Update; the new tenant can then be selected and used.
        call("PUT", TENANTS + "/" + id, p.token(), null,
                Map.of("name", "IT Crud Renamed", "timezone", "UTC", "status", "ACTIVE"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.name").value("IT Crud Renamed"))
                .andExpect(jsonPath("$.data.code").value("IT-CRUD-01"));
        call("POST", "/api/v1/platform/switch-tenant", p.token(), null, Map.of("tenantId", id))
                .andExpect(status().isOk());
        call("PUT", TENANTS + "/" + id, p.token(), null, Map.of("name", "x", "timezone", "Mars/Base", "status", "ACTIVE"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.extend.errorCode").value("INVALID_VALUE"));

        // Delete = close (soft); the tenant stays listed with status CLOSED and can no longer be selected.
        call("DELETE", TENANTS + "/" + id, p.token(), null, null).andExpect(status().isOk());
        get_(TENANTS + "/" + id, p.token()).andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("CLOSED"));
        JsonNode closed = body(get_(TENANTS + "?status=CLOSED", p.token()).andExpect(status().isOk()));
        assertThat(closed.at("/data").findValuesAsText("code")).contains("IT-CRUD-01");
        call("POST", "/api/v1/platform/switch-tenant", p.token(), null, Map.of("tenantId", id))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.extend.errorCode").value("INVALID_TENANT"));
        assertThat(count("SELECT COUNT(*) FROM dbo.audit_log WHERE tenant_id = ? AND action = 'TENANT_CLOSE'", id))
                .isEqualTo(1);
    }

    @Test
    void createCanCopyRolePermissionsFromAnotherTenant() throws Exception {
        PlatformSession p = platform();
        Session source = session("ADMIN");
        long sourceRows =count("SELECT COUNT(*) FROM dbo.role_permissions WHERE tenant_id = ?", source.tenantId());

        long id = body(call("POST", TENANTS, p.token(), null, Map.of("code", "IT-CRUD-COPY", "name", "Copy",
                "copyRolePermissionsFromTenantId", source.tenantId())).andExpect(status().isCreated()))
                .at("/data/id").asLong();
        assertThat(count("SELECT COUNT(*) FROM dbo.role_permissions WHERE tenant_id = ?", id)).isEqualTo(sourceRows);

        call("POST", TENANTS, p.token(), null, Map.of("code", "IT-CRUD-BAD", "name", "Bad",
                "copyRolePermissionsFromTenantId", 999_999_999L))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.extend.errorCode").value("INVALID_REFERENCE"));
    }

    @Test
    void suspendingATenantLocksOutItsUsersAndReactivatingRestoresAccess() throws Exception {
        PlatformSession p = platform();
        Session a = session("ADMIN");
        get_("/api/v1/users", a.token()).andExpect(status().isOk());

        call("PUT", TENANTS + "/" + a.tenantId(), p.token(), null,
                Map.of("name", a.tenant().getName(), "status", "SUSPENDED")).andExpect(status().isOk());
        get_("/api/v1/users", a.token()).andExpect(status().isUnauthorized());

        call("PUT", TENANTS + "/" + a.tenantId(), p.token(), null,
                Map.of("name", a.tenant().getName(), "status", "ACTIVE")).andExpect(status().isOk());
        get_("/api/v1/users", a.token()).andExpect(status().isOk());
    }

    @Test
    void tenantUsersCannotManageTenants() throws Exception {
        Session a = session("ADMIN");
        get_(TENANTS, a.token()).andExpect(status().isForbidden());
        get_(TENANTS + "/" + a.tenantId(), a.token()).andExpect(status().isForbidden());
        call("POST", TENANTS, a.token(), null, Map.of("code", "IT-CRUD-NO", "name", "No"))
                .andExpect(status().isForbidden());
        call("PUT", TENANTS + "/" + a.tenantId(), a.token(), null, Map.of("name", "x", "status", "ACTIVE"))
                .andExpect(status().isForbidden());
        call("DELETE", TENANTS + "/" + a.tenantId(), a.token(), null, null).andExpect(status().isForbidden());
        assertThat(count("SELECT COUNT(*) FROM dbo.tenants WHERE id = ? AND status = 'ACTIVE'", a.tenantId())).isEqualTo(1);
    }
}
