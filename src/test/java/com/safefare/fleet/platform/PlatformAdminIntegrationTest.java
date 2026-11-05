package com.safefare.fleet.platform;

import com.fasterxml.jackson.databind.JsonNode;
import com.safefare.fleet.support.RbacTestSupport;
import com.safefare.fleet.tenant.Tenant;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.nullValue;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** The central Safe-Fare Admin (tenant_id NULL, role ADMIN) and tenant selection with X-Tenant-Id. */
class PlatformAdminIntegrationTest extends RbacTestSupport {

    @Test
    void safeFareAdminSignsInWithoutTenantAndNeedsATenantForTenantData() throws Exception {
        PlatformSession p = platform();
        get_("/api/v1/me", p.token()).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.platform").value(true))
                .andExpect(jsonPath("$.data.tenantId").value(nullValue()))
                .andExpect(jsonPath("$.data.role.code").value("ADMIN"));
        JsonNode me = body(get_("/api/v1/me/permissions", p.token()).andExpect(status().isOk()));
        assertThat(me.at("/data/platform").asBoolean()).isTrue();
        assertThat(me.at("/data/permissions").toString())
                .contains("tenant.all", "role.manage", "permission.manage", "menu.manage", "user.read")
                .doesNotContain("\"driver.app\"");

        // Creating a record needs a tenant; reads without one cover every tenant (see allTenantReads...).
        call("POST", "/api/v1/users", p.token(), null, newUser("no-tenant@it.test", role("VIEWER").getId()))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.extend.errorCode").value("TENANT_REQUIRED"));
        call("GET", "/api/v1/roles/" + role("DISPATCHER").getId() + "/permissions", p.token(), null, null)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.extend.errorCode").value("TENANT_REQUIRED"));
        // Only one platform login path: a tenant login with the platform user's e-mail fails.
        Tenant t = tenant();
        postJson("/api/v1/auth/login", null, Map.of("tenantCode", t.getCode(), "login", p.user().getEmail(),
                "password", PASSWORD)).andExpect(status().isUnauthorized());
    }

    @Test
    void selectsATenantAndManagesItsUsersWithoutShadowAccounts() throws Exception {
        PlatformSession p = platform();
        Session a = session("ADMIN");
        Session b = session("ADMIN");

        JsonNode tenants = body(get_("/api/v1/platform/tenants", p.token()).andExpect(status().isOk()));
        assertThat(tenants.at("/data").findValuesAsText("code")).contains(a.tenant().getCode(), b.tenant().getCode());

        call("POST", "/api/v1/platform/switch-tenant", p.token(), null, Map.of("tenantId", a.tenantId()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.tenantId").value(a.tenantId()))
                .andExpect(jsonPath("$.data.header").value(TENANT_HEADER));
        JsonNode current = body(get_("/api/v1/platform/tenants", p.token(), a.tenantId()));
        for (JsonNode t : current.at("/data")) {
            assertThat(t.path("current").asBoolean()).isEqualTo(t.path("id").asLong() == a.tenantId());
        }

        // Tenant A selected: only A's users.
        get_("/api/v1/users", p.token(), a.tenantId()).andExpect(status().isOk()).andExpect(jsonPath("$.total").value(1));
        get_("/api/v1/users/" + b.user().getId(), p.token(), a.tenantId()).andExpect(status().isNotFound());
        // Switching is just another header value: same token.
        get_("/api/v1/users/" + b.user().getId(), p.token(), b.tenantId()).andExpect(status().isOk());

        JsonNode created = body(call("POST", "/api/v1/users", p.token(), b.tenantId(),
                newUser("made-by-platform@it.test", role("OPERATOR").getId()))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.parentUserId").value(nullValue())));
        long id = created.at("/data/id").asLong();
        assertThat(count("SELECT COUNT(*) FROM dbo.users WHERE id = ? AND tenant_id = ?", id, b.tenantId())).isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM dbo.audit_log WHERE tenant_id = ? AND actor_user_id = ? AND action = 'USER_CREATE'",
                b.tenantId(), p.user().getId())).isEqualTo(1);

        // No per-tenant copies of the Safe-Fare Admin.
        assertThat(count("SELECT COUNT(*) FROM dbo.users WHERE email = ? AND deleted_at IS NULL", p.user().getEmail()))
                .isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM dbo.users WHERE email = ? AND tenant_id IS NOT NULL", p.user().getEmail()))
                .isZero();
    }

    @Test
    void allTenantReadsWithoutHeaderAndRecordTenantForSingleRecords() throws Exception {
        PlatformSession p = platform();
        Session a = session("ADMIN");
        Session b = session("ADMIN");

        // Lists without X-Tenant-Id cover every tenant; with it, only that tenant.
        JsonNode all = body(get_("/api/v1/users", p.token()).andExpect(status().isOk()));
        assertThat(all.at("/total").asLong()).isGreaterThanOrEqualTo(2);
        assertThat(count("SELECT COUNT(*) FROM dbo.users WHERE deleted_at IS NULL AND tenant_id IN (?, ?)",
                a.tenantId(), b.tenantId())).isEqualTo(2);
        JsonNode ids = body(get_("/api/v1/users", p.token(), null));
        assertThat(ids.at("/data").findValuesAsText("email")).isNotEmpty();
        get_("/api/v1/users", p.token(), a.tenantId()).andExpect(status().isOk()).andExpect(jsonPath("$.total").value(1));
        get_("/api/v1/drivers", p.token()).andExpect(status().isOk());
        get_("/api/v1/dashboard/overview", p.token()).andExpect(status().isOk());

        // One record without X-Tenant-Id: runs in that record's tenant (read, update, delete).
        get_("/api/v1/users/" + b.user().getId(), p.token()).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.email").value(b.user().getEmail()));
        long id = body(call("POST", "/api/v1/users", p.token(), b.tenantId(),
                newUser("record-tenant@it.test", role("VIEWER").getId())).andExpect(status().isCreated()))
                .at("/data/id").asLong();
        call("PUT", "/api/v1/users/" + id, p.token(), null,
                userUpdate("Renamed by platform", "record-tenant@it.test", role("VIEWER").getId()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.displayName").value("Renamed by platform"));
        assertThat(count("SELECT COUNT(*) FROM dbo.audit_log WHERE tenant_id = ? AND actor_user_id = ? AND action = 'USER_UPDATE'",
                b.tenantId(), p.user().getId())).isEqualTo(1);
        call("DELETE", "/api/v1/users/" + id, p.token(), null, null).andExpect(status().isOk());
        assertThat(count("SELECT COUNT(*) FROM dbo.users WHERE id = ? AND tenant_id = ? AND deleted_at IS NOT NULL",
                id, b.tenantId())).isEqualTo(1);

        // A write about a record that does not exist.
        call("DELETE", "/api/v1/users/999999999", p.token(), null, null).andExpect(status().isNotFound());

        // Tenant users are unchanged: their own tenant only.
        get_("/api/v1/users", a.token()).andExpect(status().isOk()).andExpect(jsonPath("$.total").value(1));
        get_("/api/v1/users/" + b.user().getId(), a.token()).andExpect(status().isNotFound());
        call("PUT", "/api/v1/users/" + b.user().getId(), a.token(), null,
                userUpdate("x", b.user().getEmail(), role("VIEWER").getId())).andExpect(status().isNotFound());
    }

    @Test
    void invalidOrInactiveTenantContextIsRejected() throws Exception {
        PlatformSession p = platform();
        get_("/api/v1/users", p.token(), 999_999_999L)
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.extend.errorCode").value("INVALID_TENANT"));
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/api/v1/users")
                        .header("Authorization", p.bearer()).header(TENANT_HEADER, "abc"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.extend.errorCode").value("INVALID_TENANT"));

        Tenant suspended = tenant();
        jdbc.update("UPDATE dbo.tenants SET status = 'SUSPENDED' WHERE id = ?", suspended.getId());
        entityManager.clear(); // the plain SQL update bypassed JPA's first-level cache in this test transaction
        permissionResolver.invalidateTenant(suspended.getId());
        get_("/api/v1/users", p.token(), suspended.getId())
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.extend.errorCode").value("INVALID_TENANT"));
        call("POST", "/api/v1/platform/switch-tenant", p.token(), null, Map.of("tenantId", suspended.getId()))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.extend.errorCode").value("INVALID_TENANT"));
    }

    @Test
    void tenantIdQueryParamIsOptionalAndWorksLikeTheHeader() throws Exception {
        PlatformSession p = platform();
        Session a = session("ADMIN");
        Session b = session("ADMIN");

        // Optional: without it, admin reads cover every tenant and tenant users use their token's tenant.
        get_("/api/v1/users", p.token()).andExpect(status().isOk());
        get_("/api/v1/users", a.token()).andExpect(status().isOk()).andExpect(jsonPath("$.total").value(1));

        // Admin: ?tenantId= scopes reads and chooses the tenant for creates; the actor is audited.
        get_("/api/v1/users?tenantId=" + a.tenantId(), p.token())
                .andExpect(status().isOk()).andExpect(jsonPath("$.total").value(1));
        long id = body(call("POST", "/api/v1/users?tenantId=" + b.tenantId(), p.token(), null,
                newUser("param-tenant@it.test", role("VIEWER").getId())).andExpect(status().isCreated()))
                .at("/data/id").asLong();
        assertThat(count("SELECT COUNT(*) FROM dbo.users WHERE id = ? AND tenant_id = ?", id, b.tenantId())).isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM dbo.audit_log WHERE tenant_id = ? AND actor_user_id = ? AND action = 'USER_CREATE'",
                b.tenantId(), p.user().getId())).isEqualTo(1);

        // Header and param naming different tenants is rejected; an unknown tenant is rejected.
        call("GET", "/api/v1/users?tenantId=" + b.tenantId(), p.token(), a.tenantId(), null)
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.extend.errorCode").value("INVALID_TENANT"));
        get_("/api/v1/users?tenantId=999999999", p.token())
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.extend.errorCode").value("INVALID_TENANT"));

        // Tenant user: own tenant id is accepted, any other is denied.
        get_("/api/v1/users?tenantId=" + a.tenantId(), a.token()).andExpect(status().isOk());
        get_("/api/v1/users?tenantId=" + b.tenantId(), a.token())
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.extend.errorCode").value("TENANT_ACCESS_DENIED"));
    }

    @Test
    void listRowsCarryTenantIdAndTenantName() throws Exception {
        PlatformSession p = platform();
        Session a = session("ADMIN");
        Session b = session("ADMIN");

        // Tenant user: every row is the user's tenant.
        JsonNode own = body(get_("/api/v1/users", a.token()).andExpect(status().isOk()));
        assertThat(own.at("/data")).isNotEmpty();
        for (JsonNode row : own.at("/data")) {
            assertThat(row.path("tenantId").asLong()).isEqualTo(a.tenantId());
            assertThat(row.path("tenantName").asText()).isEqualTo(a.tenant().getName());
        }

        // Admin, all tenants: each row carries its own tenant (looked up per row).
        JsonNode all = body(get_("/api/v1/users?pageSize=100", p.token()).andExpect(status().isOk()));
        Map<String, JsonNode> byEmail = new java.util.HashMap<>();
        all.at("/data").forEach(r -> byEmail.put(r.path("email").asText(), r));
        // pageSize 100 may not reach these users on a large shared DB; query them by keyword instead.
        for (Session s : List.of(a, b)) {
            JsonNode row = byEmail.get(s.user().getEmail());
            if (row == null) {
                row = body(get_("/api/v1/users?keyword=" + s.user().getEmail(), p.token())).at("/data/0");
            }
            assertThat(row.path("tenantId").asLong()).isEqualTo(s.tenantId());
            assertThat(row.path("tenantName").asText()).isEqualTo(s.tenant().getName());
        }

        // Admin with ?tenantId=: that tenant on every row; the row's tenantId can be sent back for an operation.
        JsonNode selected = body(get_("/api/v1/users?tenantId=" + b.tenantId(), p.token()).andExpect(status().isOk()));
        JsonNode first = selected.at("/data/0");
        assertThat(first.path("tenantId").asLong()).isEqualTo(b.tenantId());
        assertThat(first.path("tenantName").asText()).isEqualTo(b.tenant().getName());
        get_("/api/v1/users/" + first.path("id").asLong() + "?tenantId=" + first.path("tenantId").asLong(), p.token())
                .andExpect(status().isOk());

        // Detail responses are unchanged.
        get_("/api/v1/users/" + a.user().getId(), a.token()).andExpect(jsonPath("$.data.tenantName").doesNotExist());
    }

    @Test
    void tenantUsersCannotSwitchTenantsOrUsePlatformApis() throws Exception {
        Session a = session("ADMIN");
        Session b = session("ADMIN");

        get_("/api/v1/users", a.token(), b.tenantId())
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.extend.errorCode").value("TENANT_ACCESS_DENIED"));
        get_("/api/v1/users/" + b.user().getId(), a.token(), b.tenantId()).andExpect(status().isForbidden());
        get_("/api/v1/users", a.token(), a.tenantId()).andExpect(status().isOk()).andExpect(jsonPath("$.total").value(1));
        get_("/api/v1/platform/tenants", a.token()).andExpect(status().isForbidden());
        call("POST", "/api/v1/platform/switch-tenant", a.token(), null, Map.of("tenantId", b.tenantId()))
                .andExpect(status().isForbidden());

        // A tenant id inside the body is never used to choose the tenant.
        Map<String, Object> body = newUser("body-tenant@it.test", role("OPERATOR").getId());
        body.put("tenantId", b.tenantId());
        long id = body(call("POST", "/api/v1/users", a.token(), null, body).andExpect(status().isCreated()))
                .at("/data/id").asLong();
        assertThat(count("SELECT COUNT(*) FROM dbo.users WHERE id = ? AND tenant_id = ?", id, a.tenantId())).isEqualTo(1);
    }

    @Test
    void safeFareAdminManagesGlobalRolesPermissionsAndMenusTenantAdminsCannot() throws Exception {
        PlatformSession p = platform();
        Session tenantAdmin = session("ADMIN");

        long roleId = body(call("POST", "/api/v1/roles", p.token(), null,
                Map.of("code", "IT_AUDITOR", "description", "Integration auditor"))
                .andExpect(status().isCreated())).at("/data/id").asLong();
        assertThat(count("SELECT COUNT(*) FROM dbo.roles WHERE code = 'IT_AUDITOR'")).isEqualTo(1);
        call("POST", "/api/v1/roles", tenantAdmin.token(), null, Map.of("code", "IT_HACK", "description", "x"))
                .andExpect(status().isForbidden());
        call("PUT", "/api/v1/roles/" + roleId, tenantAdmin.token(), null, Map.of("description", "renamed"))
                .andExpect(status().isForbidden());
        call("DELETE", "/api/v1/roles/" + roleId, tenantAdmin.token(), null, null).andExpect(status().isForbidden());
        call("PUT", "/api/v1/roles/" + roleId, p.token(), null, Map.of("description", "Renamed auditor"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.description").value("Renamed auditor"));

        call("POST", "/api/v1/permissions", p.token(), null,
                Map.of("code", "it.custom.read", "description", "Integration custom", "scope", "TENANT"))
                .andExpect(status().isCreated());
        call("POST", "/api/v1/permissions", tenantAdmin.token(), null,
                Map.of("code", "it.other.read", "description", "x", "scope", "TENANT"))
                .andExpect(status().isForbidden());
        JsonNode tenantCatalog = body(get_("/api/v1/permissions", tenantAdmin.token()).andExpect(status().isOk()));
        assertThat(tenantCatalog.at("/data").findValuesAsText("scope")).containsOnly("TENANT");
        assertThat(tenantCatalog.at("/data").findValuesAsText("code")).contains("it.custom.read");
        JsonNode platformCatalog = body(get_("/api/v1/permissions", p.token()).andExpect(status().isOk()));
        assertThat(platformCatalog.at("/data").findValuesAsText("code")).contains("tenant.all", "role.manage");

        get_("/api/v1/menus", tenantAdmin.token()).andExpect(status().isForbidden());
        long menuId = body(call("POST", "/api/v1/menus", p.token(), null,
                Map.of("menuKey", "it.screen", "title", "IT Screen", "routePath", "/it-screen"))
                .andExpect(status().isCreated())).at("/data/id").asLong();
        List<Map<String, Object>> ops = List.of(Map.of("operation", "READ", "permissionCode", "it.custom.read", "label", "IT"));
        call("PUT", "/api/v1/menus/" + menuId + "/operations", tenantAdmin.token(), null, Map.of("operations", ops))
                .andExpect(status().isForbidden());
        call("PUT", "/api/v1/menus/" + menuId + "/operations", p.token(), null, Map.of("operations", ops))
                .andExpect(status().isOk());
        get_("/api/v1/screens/it.screen/operations", tenantAdmin.token()).andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].permissionCode").value("it.custom.read"));

        call("DELETE", "/api/v1/roles/" + roleId, p.token(), null, null).andExpect(status().isOk());
        assertThat(count("SELECT COUNT(*) FROM dbo.roles WHERE code = 'IT_AUDITOR'")).isZero();
    }
}
