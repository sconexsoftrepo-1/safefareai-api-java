package com.safefare.fleet.security;

import com.fasterxml.jackson.databind.JsonNode;
import com.safefare.fleet.support.RbacTestSupport;
import com.safefare.fleet.user.User;
import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** READ / CREATE / UPDATE / DELETE are independent permissions, enforced on the API. */
class GranularPermissionIntegrationTest extends RbacTestSupport {

    private long viewer() {
        return role("VIEWER").getId();
    }

    /** Authorization passed: anything but 401 / 403 (vendor-backed reads may report 503 without vendor data). */
    private static void assertNotForbidden(org.springframework.test.web.servlet.ResultActions result) {
        int status = result.andReturn().getResponse().getStatus();
        assertThat(status).isNotIn(401, 403);
    }

    private User target(Session s) {
        return userWithoutGrants(s.tenant(), "VIEWER", "target@" + s.tenant().getCode().toLowerCase() + ".test");
    }

    @Test
    void userReadDoesNotAllowCreateUpdateOrDelete() throws Exception {
        Session s = sessionWith("DISPATCHER", "user.read");
        User t = target(s);
        get_("/api/v1/users", s.token()).andExpect(status().isOk());
        get_("/api/v1/users/" + t.getId(), s.token()).andExpect(status().isOk());
        call("POST", "/api/v1/users", s.token(), null, newUser("r1@it.test", viewer())).andExpect(status().isForbidden());
        call("PUT", "/api/v1/users/" + t.getId(), s.token(), null, userUpdate("x", t.getEmail(), viewer()))
                .andExpect(status().isForbidden());
        call("PATCH", "/api/v1/users/" + t.getId() + "/status", s.token(), null, Map.of("status", "DISABLED"))
                .andExpect(status().isForbidden());
        call("DELETE", "/api/v1/users/" + t.getId(), s.token(), null, null).andExpect(status().isForbidden());
    }

    @Test
    void userCreateDoesNotAllowReadUpdateOrDelete() throws Exception {
        Session s = sessionWith("DISPATCHER", "user.create");
        long id = body(call("POST", "/api/v1/users", s.token(), null, newUser("c1@it.test", viewer()))
                .andExpect(status().isCreated())).at("/data/id").asLong();
        get_("/api/v1/users", s.token()).andExpect(status().isForbidden());
        get_("/api/v1/users/" + id, s.token()).andExpect(status().isForbidden());
        call("PUT", "/api/v1/users/" + id, s.token(), null, userUpdate("x", "c1@it.test", viewer()))
                .andExpect(status().isForbidden());
        call("DELETE", "/api/v1/users/" + id, s.token(), null, null).andExpect(status().isForbidden());
    }

    @Test
    void userUpdateDoesNotAllowCreateOrDelete() throws Exception {
        Session s = sessionWith("DISPATCHER", "user.update");
        User t = target(s);
        call("PUT", "/api/v1/users/" + t.getId(), s.token(), null, userUpdate("Renamed", t.getEmail(), viewer()))
                .andExpect(status().isOk());
        call("PATCH", "/api/v1/users/" + t.getId() + "/status", s.token(), null, Map.of("status", "DISABLED"))
                .andExpect(status().isOk());
        call("POST", "/api/v1/users", s.token(), null, newUser("u1@it.test", viewer())).andExpect(status().isForbidden());
        call("DELETE", "/api/v1/users/" + t.getId(), s.token(), null, null).andExpect(status().isForbidden());
        get_("/api/v1/users", s.token()).andExpect(status().isForbidden());
    }

    @Test
    void userDeleteDoesNotAllowCreateOrUpdate() throws Exception {
        Session s = sessionWith("DISPATCHER", "user.delete");
        User t = target(s);
        call("POST", "/api/v1/users", s.token(), null, newUser("d1@it.test", viewer())).andExpect(status().isForbidden());
        call("PUT", "/api/v1/users/" + t.getId(), s.token(), null, userUpdate("x", t.getEmail(), viewer()))
                .andExpect(status().isForbidden());
        call("DELETE", "/api/v1/users/" + t.getId(), s.token(), null, null).andExpect(status().isOk());
    }

    @Test
    void readOnlyAccessOnOtherModulesDoesNotAllowDeletes() throws Exception {
        Session s = sessionWith("VIEWER", "driver.read", "device.read", "geofence.read", "group.read",
                "maintenance.read", "alarm.rule.read", "dispatch.read", "workforce.read");
        get_("/api/v1/drivers", s.token()).andExpect(status().isOk());
        // Vendor-backed reads: a new tenant without vendor or local data may answer 503; only authorization matters.
        assertNotForbidden(get_("/api/v1/devices", s.token()));
        assertNotForbidden(get_("/api/v1/geofences", s.token()));
        get_("/api/v1/alarm-rules", s.token()).andExpect(status().isOk());
        get_("/api/v1/dispatches", s.token()).andExpect(status().isOk());
        get_("/api/v1/leave-requests", s.token()).andExpect(status().isOk());
        for (String url : List.of("/api/v1/drivers/1", "/api/v1/devices/1", "/api/v1/geofences/1", "/api/v1/groups/1",
                "/api/v1/alarm-rules/1", "/api/v1/trips/1")) {
            call("DELETE", url, s.token(), null, null).andExpect(status().isForbidden());
        }
        call("POST", "/api/v1/maintenance-reminders/1/complete", s.token(), null, Map.of()).andExpect(status().isForbidden());
        call("POST", "/api/v1/dispatches/1/cancel", s.token(), null, Map.of("reason", "x")).andExpect(status().isForbidden());
        call("POST", "/api/v1/leave-requests/1/approve", s.token(), null, Map.of()).andExpect(status().isForbidden());
        // device.read no longer implies driver / geofence / dispatch access
        Session devicesOnly = sessionWith("VIEWER", "device.read");
        get_("/api/v1/drivers", devicesOnly.token()).andExpect(status().isForbidden());
        get_("/api/v1/geofences", devicesOnly.token()).andExpect(status().isForbidden());
        get_("/api/v1/dispatches", devicesOnly.token()).andExpect(status().isForbidden());
    }

    @Test
    void legacyManageCodesCannotBypassGranularChecks() throws Exception {
        List<String> legacy = List.of("user.manage", "device.manage", "driver.manage", "geofence.manage", "group.write",
                "alarm.rule.manage", "trip.manage");
        for (String code : legacy) {
            assertThat(count("SELECT COUNT(*) FROM dbo.permissions WHERE code = ?", code)).as(code).isZero();
        }
        // Even if a legacy code were re-created and granted, it authorises nothing.
        for (String code : legacy) {
            jdbc.update("INSERT INTO dbo.permissions (code, description, scope) VALUES (?, 'legacy', 'TENANT')", code);
        }
        permissionResolver.invalidateCatalog();
        Session s = sessionWith("DISPATCHER", legacy.toArray(String[]::new));
        User t = target(s);
        get_("/api/v1/users", s.token()).andExpect(status().isForbidden());
        call("POST", "/api/v1/users", s.token(), null, newUser("l1@it.test", viewer())).andExpect(status().isForbidden());
        call("DELETE", "/api/v1/users/" + t.getId(), s.token(), null, null).andExpect(status().isForbidden());
        get_("/api/v1/drivers", s.token()).andExpect(status().isForbidden());
        call("DELETE", "/api/v1/devices/1", s.token(), null, null).andExpect(status().isForbidden());
        call("DELETE", "/api/v1/geofences/1", s.token(), null, null).andExpect(status().isForbidden());
        call("DELETE", "/api/v1/trips/1", s.token(), null, null).andExpect(status().isForbidden());
        permissionResolver.invalidateCatalog();
    }

    @Test
    void tenantAdminHasEveryTenantPermissionOnlyInItsOwnTenant() throws Exception {
        Session a = session("ADMIN");
        Session b = session("ADMIN");
        JsonNode me = body(get_("/api/v1/me/permissions", a.token()).andExpect(status().isOk()));
        Set<String> held = new HashSet<>();
        me.at("/data/permissions").forEach(n -> held.add(n.asText()));
        Set<String> tenantCodes = new HashSet<>(jdbc.queryForList(
                "SELECT code FROM dbo.permissions WHERE scope = 'TENANT' AND code <> 'driver.app'", String.class));
        assertThat(held).containsAll(tenantCodes);
        assertThat(held).doesNotContain("tenant.all", "role.manage", "menu.manage", "permission.manage",
                "reference.manage", "driver.app");

        for (String url : List.of("/api/v1/users", "/api/v1/drivers", "/api/v1/devices", "/api/v1/geofences",
                "/api/v1/roles/permission-matrix", "/api/v1/audit-logs")) {
            assertNotForbidden(get_(url, a.token()));
        }
        get_("/api/v1/users/" + b.user().getId(), a.token()).andExpect(status().isNotFound());
        get_("/api/v1/users", a.token(), b.tenantId()).andExpect(status().isForbidden());
        get_("/api/v1/platform/tenants", a.token()).andExpect(status().isForbidden());
        get_("/api/v1/menus", a.token()).andExpect(status().isForbidden());
        call("POST", "/api/v1/roles", a.token(), null, Map.of("code", "IT_X", "description", "x")).andExpect(status().isForbidden());
        call("POST", "/api/v1/permissions", a.token(), null,
                Map.of("code", "it.x.read", "description", "x", "scope", "TENANT")).andExpect(status().isForbidden());
    }

    @Test
    void frontendPermissionsMatchBackendAuthorization() throws Exception {
        Session s = sessionWith("VIEWER", "user.read", "driver.read", "driver.update");
        JsonNode me = body(get_("/api/v1/me/permissions", s.token()).andExpect(status().isOk()));

        JsonNode users = screen(me, "user_management");
        assertThat(users.isMissingNode()).isFalse();
        assertThat(users.path("readOnly").asBoolean()).isTrue();
        JsonNode usersResource = resource(users, "Users");
        assertThat(usersResource.path("read").asBoolean()).isTrue();
        assertThat(usersResource.path("create").asBoolean()).isFalse();
        assertThat(usersResource.path("update").asBoolean()).isFalse();
        assertThat(usersResource.path("delete").asBoolean()).isFalse();

        JsonNode drivers = resource(screen(me, "drivers"), "Drivers");
        assertThat(drivers.path("read").asBoolean()).isTrue();
        assertThat(drivers.path("update").asBoolean()).isTrue();
        assertThat(drivers.path("create").asBoolean()).isFalse();
        assertThat(drivers.path("delete").asBoolean()).isFalse();
        assertThat(screen(me, "vehicles_assets").isMissingNode()).isTrue();
        assertThat(screen(me, "global_roles").isMissingNode()).isTrue();

        // Every operation flag equals "the permission is held", which is what the API checks.
        Set<String> held = new HashSet<>();
        me.at("/data/permissions").forEach(n -> held.add(n.asText()));
        for (JsonNode screen : me.at("/data/screens")) {
            for (JsonNode op : screen.path("operations")) {
                assertThat(op.path("allowed").asBoolean()).isEqualTo(held.contains(op.path("permissionCode").asText()));
            }
        }
        get_("/api/v1/users", s.token()).andExpect(status().isOk());
        call("POST", "/api/v1/users", s.token(), null, newUser("f1@it.test", viewer())).andExpect(status().isForbidden());
        get_("/api/v1/devices", s.token()).andExpect(status().isForbidden());
        call("DELETE", "/api/v1/drivers/1", s.token(), null, null).andExpect(status().isForbidden());
    }
}
