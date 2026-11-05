package com.safefare.fleet.role;

import com.fasterxml.jackson.databind.JsonNode;
import com.safefare.fleet.support.RbacTestSupport;
import com.safefare.fleet.tenant.Tenant;
import com.safefare.fleet.user.User;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Global roles with tenant-specific role permissions. */
class TenantRolePermissionsIntegrationTest extends RbacTestSupport {

    private long dispatcher() {
        return role("DISPATCHER").getId();
    }

    private static List<String> codes(JsonNode node) {
        List<String> list = new ArrayList<>();
        node.forEach(n -> list.add(n.asText()));
        return list;
    }

    @Test
    void globalRolesAreSharedAndNotDuplicatedPerTenant() throws Exception {
        for (String code : List.of("ADMIN", "FLEET OWNER", "OPERATOR", "DRIVER", "DISPATCHER", "VIEWER")) {
            assertThat(count("SELECT COUNT(*) FROM dbo.roles WHERE code = ?", code)).as(code).isEqualTo(1);
        }
        assertThat(count("SELECT COUNT(*) FROM dbo.roles WHERE code IN ('PLATFORM_ADMIN', 'SUPER_ADMIN')")).isZero();
        assertThat(count("SELECT COUNT(*) FROM sys.columns WHERE object_id = OBJECT_ID('dbo.roles') AND name = 'tenant_id'"))
                .isZero();

        Session a = session("ADMIN");
        Session b = session("ADMIN");
        JsonNode rolesA = body(get_("/api/v1/roles", a.token()).andExpect(status().isOk()));
        JsonNode rolesB = body(get_("/api/v1/roles", b.token()).andExpect(status().isOk()));
        assertThat(rolesA.at("/data").findValuesAsText("id")).isEqualTo(rolesB.at("/data").findValuesAsText("id"));
        assertThat(rolesA.at("/data").findValuesAsText("code")).doesNotHaveDuplicates();
    }

    @Test
    void sameRoleHasDifferentPermissionsPerTenantAndChangesStayInTheirTenant() throws Exception {
        Session a = session("ADMIN");
        Session b = session("ADMIN");
        String url = "/api/v1/roles/" + dispatcher() + "/permissions";

        call("PUT", url, a.token(), null, Map.of("permissionCodes", List.of("user.read", "driver.read")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.tenantId").value(a.tenantId()));
        call("PUT", url, b.token(), null,
                Map.of("permissionCodes", List.of("user.read", "user.create", "driver.read", "driver.create")))
                .andExpect(status().isOk());

        assertThat(codes(body(get_(url, a.token())).at("/data/permissionCodes"))).containsExactly("driver.read", "user.read");
        assertThat(codes(body(get_(url, b.token())).at("/data/permissionCodes")))
                .containsExactly("driver.create", "driver.read", "user.create", "user.read");

        call("POST", url, a.token(), null, Map.of("permissionCodes", List.of("trip.create"))).andExpect(status().isOk());
        call("DELETE", url + "?codes=user.read", a.token(), null, null).andExpect(status().isOk());
        assertThat(granted(a.tenant(), "DISPATCHER")).containsExactly("driver.read", "trip.create");
        assertThat(granted(b.tenant(), "DISPATCHER")).containsExactly("driver.create", "driver.read", "user.create", "user.read");

        JsonNode matrix = body(get_("/api/v1/roles/permission-matrix", b.token()).andExpect(status().isOk()));
        assertThat(matrix.at("/data/tenantId").asLong()).isEqualTo(b.tenantId());
        for (JsonNode r : matrix.at("/data/roles")) {
            if ("DISPATCHER".equals(r.path("roleCode").asText())) {
                assertThat(r.path("permissionCodes").size()).isEqualTo(4);
            }
            if ("ADMIN".equals(r.path("roleCode").asText())) {
                assertThat(r.path("fullAccess").asBoolean()).isTrue();
                assertThat(r.path("editable").asBoolean()).isFalse();
            }
        }
        assertThat(matrix.at("/data/permissions").findValuesAsText("scope")).containsOnly("TENANT");
    }

    @Test
    void tenantUsersCannotReadOrChangeAnotherTenantsAssignments() throws Exception {
        Session a = session("ADMIN");
        Session b = session("ADMIN");
        grant(b.tenant(), "DISPATCHER", "user.read");
        String url = "/api/v1/roles/" + dispatcher() + "/permissions";

        call("GET", url, a.token(), b.tenantId(), null)
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.extend.errorCode").value("TENANT_ACCESS_DENIED"));
        call("PUT", url, a.token(), b.tenantId(), Map.of("permissionCodes", List.of("user.delete")))
                .andExpect(status().isForbidden());
        call("DELETE", url + "?codes=user.read", a.token(), b.tenantId(), null).andExpect(status().isForbidden());
        assertThat(granted(b.tenant(), "DISPATCHER")).containsExactly("user.read");
    }

    @Test
    void safeFareAdminConfiguresOnlyTheSelectedTenant() throws Exception {
        PlatformSession p = platform();
        Tenant ta = tenant();
        Tenant tb = tenant();
        String url = "/api/v1/roles/" + dispatcher() + "/permissions";

        call("PUT", url, p.token(), ta.getId(), Map.of("permissionCodes", List.of("user.read")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.tenantId").value(ta.getId()));
        call("PUT", url, p.token(), tb.getId(), Map.of("permissionCodes", List.of("driver.read", "driver.create")))
                .andExpect(status().isOk());
        assertThat(granted(ta, "DISPATCHER")).containsExactly("user.read");
        assertThat(granted(tb, "DISPATCHER")).containsExactly("driver.create", "driver.read");

        call("PUT", url, p.token(), null, Map.of("permissionCodes", List.of("user.read")))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.extend.errorCode").value("TENANT_REQUIRED"));
    }

    @Test
    void platformPermissionsAndTheAdminRoleCannotBeAssigned() throws Exception {
        PlatformSession p = platform();
        Session a = session("ADMIN");
        Tenant t = tenant();
        String url = "/api/v1/roles/" + dispatcher() + "/permissions";

        for (String platformCode : List.of("tenant.all", "role.manage", "menu.manage", "permission.manage")) {
            call("PUT", url, p.token(), t.getId(), Map.of("permissionCodes", List.of("user.read", platformCode)))
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.extend.errorCode").value("PLATFORM_PERMISSION"));
        }
        call("POST", url, a.token(), null, Map.of("permissionCodes", List.of("tenant.all")))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.extend.errorCode").value("PLATFORM_PERMISSION"));
        call("PUT", "/api/v1/roles/" + role("ADMIN").getId() + "/permissions", a.token(), null,
                Map.of("permissionCodes", List.of("user.read")))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.extend.errorCode").value("PROTECTED_ROLE"));
        call("POST", url, a.token(), null, Map.of("permissionCodes", List.of("no.such.code")))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.extend.errorCode").value("INVALID_REFERENCE"));

        assertThat(count("""
                SELECT COUNT(*) FROM dbo.role_permissions rp JOIN dbo.permissions p ON p.code = rp.permission_code
                WHERE p.scope = 'PLATFORM'""")).isZero();
        assertThat(granted(t, "DISPATCHER")).isEmpty();
    }

    @Test
    void callersCannotGrantOrRemovePermissionsTheyDoNotHold() throws Exception {
        Session m = sessionWith("FLEET OWNER", "role.read", "role.permission.read", "role.permission.create",
                "role.permission.update", "role.permission.delete", "user.read");
        String url = "/api/v1/roles/" + dispatcher() + "/permissions";
        call("POST", url, m.token(), null, Map.of("permissionCodes", List.of("user.read"))).andExpect(status().isOk());
        call("POST", url, m.token(), null, Map.of("permissionCodes", List.of("user.delete"))).andExpect(status().isForbidden());
        // Not even on its own role.
        call("POST", "/api/v1/roles/" + role("FLEET OWNER").getId() + "/permissions", m.token(), null,
                Map.of("permissionCodes", List.of("audit.read"))).andExpect(status().isForbidden());
        assertThat(granted(m.tenant(), "DISPATCHER")).containsExactly("user.read");
    }

    @Test
    void rolePermissionChangesApplyToTheNextRequestWithTheSameToken() throws Exception {
        Session admin = session("ADMIN");
        User d = userWithoutGrants(admin.tenant(), "DISPATCHER", "dispatcher@" + admin.tenant().getCode().toLowerCase() + ".test");
        String token = login(admin.tenant(), d.getEmail());
        String url = "/api/v1/roles/" + dispatcher() + "/permissions";

        get_("/api/v1/users", token).andExpect(status().isForbidden());
        call("POST", url, admin.token(), null, Map.of("permissionCodes", List.of("user.read"))).andExpect(status().isOk());
        get_("/api/v1/users", token).andExpect(status().isOk());
        call("DELETE", url + "?codes=user.read", admin.token(), null, null).andExpect(status().isOk());
        get_("/api/v1/users", token).andExpect(status().isForbidden());
    }

    @Test
    void userRoleAndStatusChangesApplyToTheNextRequest() throws Exception {
        Session admin = session("ADMIN");
        grant(admin.tenant(), "DISPATCHER", "user.read");
        String email = "role-change@" + admin.tenant().getCode().toLowerCase() + ".test";
        User d = userWithoutGrants(admin.tenant(), "DISPATCHER", email);
        String token = login(admin.tenant(), email);
        get_("/api/v1/users", token).andExpect(status().isOk());

        call("PUT", "/api/v1/users/" + d.getId(), admin.token(), null, userUpdate("Now a viewer", email, role("VIEWER").getId()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.role.code").value("VIEWER"));
        get_("/api/v1/users", token).andExpect(status().isForbidden());

        call("PATCH", "/api/v1/users/" + d.getId() + "/status", admin.token(), null, Map.of("status", "DISABLED"))
                .andExpect(status().isOk());
        get_("/api/v1/me", token).andExpect(status().isUnauthorized());
    }
}
