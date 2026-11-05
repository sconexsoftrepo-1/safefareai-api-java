package com.safefare.fleet.role;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.MissingNode;
import com.safefare.fleet.support.RbacTestSupport;
import com.safefare.fleet.user.User;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Role permissions as a menu grid (GET / PUT /roles/{id}/menu-permissions) and the menus of the login response. */
class RoleMenuPermissionIntegrationTest extends RbacTestSupport {

    private long operator() {
        return role("OPERATOR").getId();
    }

    private String url(long roleId) {
        return "/api/v1/roles/" + roleId + "/menu-permissions";
    }

    @Test
    void theGridShowsEveryTenantMenuWithItsCheckboxes() throws Exception {
        Session admin = session("ADMIN");
        grant(admin.tenant(), "OPERATOR", "device.read", "group.read", "alarm.read", "alarm.handle", "own.data.read");

        JsonNode d = body(get_(url(operator()), admin.token()).andExpect(status().isOk())).at("/data");
        assertThat(d.at("/tenantId").asLong()).isEqualTo(admin.tenantId());
        assertThat(d.at("/roleCode").asText()).isEqualTo("OPERATOR");
        assertThat(d.at("/fullAccess").asBoolean()).isFalse();
        assertThat(d.at("/editable").asBoolean()).isTrue();
        List<String> keys = d.at("/menus").findValuesAsText("menuKey");
        assertThat(keys).contains("dashboard", "vehicles_assets", "alerts_events", "sensors", "role_permissions")
                .doesNotContain("tenants", "global_roles", "menu_management"); // platform screens are not assignable

        JsonNode assets = menu(d, "vehicles_assets");
        assertThat(assets.at("/access/permissionCode").asText()).isEqualTo("device.read");
        assertThat(assets.at("/access/granted").asBoolean()).isTrue();
        List<String> rows = new ArrayList<>();
        assets.at("/resources").forEach(r -> rows.add(r.at("/label").asText()));
        assertThat(rows).containsExactly("Vehicles", "Device groups", "Maintenance reminders", "Service renewals");
        JsonNode vehicles = row(assets, "Vehicles");
        assertThat(vehicles.at("/view/permissionCode").asText()).isEqualTo("device.read");
        assertThat(vehicles.at("/view/granted").asBoolean()).isTrue();
        assertThat(vehicles.at("/add/permissionCode").asText()).isEqualTo("device.create");
        assertThat(vehicles.at("/add/granted").asBoolean()).isFalse();
        assertThat(vehicles.at("/add/editable").asBoolean()).isTrue();
        JsonNode maintenance = row(assets, "Maintenance reminders");
        assertThat(maintenance.at("/delete").isNull()).isTrue(); // no such operation: no checkbox
        JsonNode renewals = row(assets, "Service renewals");
        assertThat(renewals.at("/view").isNull()).isTrue();
        assertThat(renewals.at("/actions/0/permissionCode").asText()).isEqualTo("renewal.manage");

        JsonNode alerts = menu(d, "alerts_events");
        assertThat(row(alerts, "Handle alerts").at("/actions/0/granted").asBoolean()).isTrue();
        // A shared code has the same state on every menu.
        for (String key : List.of("dashboard", "live_monitoring", "notifications")) {
            assertThat(menu(d, key).at("/access/permissionCode").asText()).as(key).isEqualTo("device.read");
            assertThat(menu(d, key).at("/access/granted").asBoolean()).as(key).isTrue();
        }
        // Permissions that no checkbox shows are listed (and kept on save).
        assertThat(texts(d.at("/otherPermissionCodes"))).contains("own.data.read");
    }

    @Test
    void submittingTheTickedBoxesUpdatesTheRoleInThatTenantOnly() throws Exception {
        Session a = session("ADMIN");
        Session b = session("ADMIN");
        grant(a.tenant(), "OPERATOR", "device.read", "video.playback", "own.data.read");
        grant(b.tenant(), "OPERATOR", "device.read", "video.playback");

        // Tick Vehicles > Add and Vehicles (registry) > View; untick Historical Video.
        JsonNode saved = body(call("PUT", url(operator()), a.token(), null,
                Map.of("permissionCodes", List.of("device.read", "device.create", "vehicle.read")))
                .andExpect(status().isOk())).at("/data");
        assertThat(row(menu(saved, "vehicles_assets"), "Vehicles").at("/add/granted").asBoolean()).isTrue();
        assertThat(menu(saved, "historical_video").at("/access/granted").asBoolean()).isFalse();

        assertThat(granted(a.tenant(), "OPERATOR"))
                .containsExactly("device.create", "device.read", "own.data.read", "vehicle.read"); // own.data.read kept
        assertThat(granted(b.tenant(), "OPERATOR")).containsExactly("device.read", "video.playback");
        assertThat(count("SELECT COUNT(*) FROM dbo.audit_log WHERE tenant_id = ? AND action = 'ROLE_PERMISSIONS_REPLACE'",
                a.tenantId())).isEqualTo(1);

        // An operator of tenant A gets the new menus in the login response.
        User op = userWithoutGrants(a.tenant(), "OPERATOR", "op@" + a.tenant().getCode().toLowerCase() + ".test");
        JsonNode login = body(postJson("/api/v1/auth/login", null, Map.of("tenantCode", a.tenant().getCode(),
                "login", op.getEmail(), "password", PASSWORD)).andExpect(status().isOk())).at("/data");
        List<String> menuKeys = login.at("/menus").findValuesAsText("menuKey");
        assertThat(menuKeys).contains("dashboard", "vehicles_assets", "vehicles")
                .doesNotContain("historical_video", "alerts_events", "user_management");
        JsonNode assets = null;
        for (JsonNode m : login.at("/menus")) {
            if ("vehicles_assets".equals(m.at("/menuKey").asText())) {
                assets = m;
            }
        }
        assertThat(assets).isNotNull();
        assertThat(resource(assets, "Vehicles").at("/create").asBoolean()).isTrue();
        assertThat(resource(assets, "Vehicles").at("/update").asBoolean()).isFalse();
        assertThat(texts(login.at("/user/permissions"))).contains("device.create");
    }

    @Test
    void adminIsFullAccessAndNotEditable() throws Exception {
        Session admin = session("ADMIN");
        long adminRole = role("ADMIN").getId();
        JsonNode d = body(get_(url(adminRole), admin.token()).andExpect(status().isOk())).at("/data");
        assertThat(d.at("/fullAccess").asBoolean()).isTrue();
        assertThat(d.at("/editable").asBoolean()).isFalse();
        assertThat(menu(d, "user_management").at("/access/granted").asBoolean()).isTrue();
        assertThat(menu(d, "user_management").at("/access/editable").asBoolean()).isFalse();
        call("PUT", url(adminRole), admin.token(), null, Map.of("permissionCodes", List.of("device.read")))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.extend.errorCode").value("PROTECTED_ROLE"));
    }

    @Test
    void codesOutsideTheGridAndUnauthorisedCallersAreRejected() throws Exception {
        Session admin = session("ADMIN");
        call("PUT", url(operator()), admin.token(), null, Map.of("permissionCodes", List.of("own.data.read")))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.extend.errorCode").value("INVALID_VALUE"));
        call("PUT", url(operator()), admin.token(), null, Map.of("permissionCodes", List.of("tenant.all")))
                .andExpect(status().isBadRequest());

        Session reader = sessionWith("DISPATCHER", "role.permission.read", "device.read");
        get_(url(operator()), reader.token()).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.editable").value(false));
        call("PUT", url(operator()), reader.token(), null, Map.of("permissionCodes", List.of("device.read")))
                .andExpect(status().isForbidden());

        Session nobody = sessionWith("OPERATOR", "device.read");
        get_(url(operator()), nobody.token()).andExpect(status().isForbidden());
    }

    @Test
    void aCallerCannotGrantPermissionsTheyDoNotHold() throws Exception {
        Session editor = sessionWith("DISPATCHER", "role.permission.read", "role.permission.update", "device.read");
        JsonNode d = body(get_(url(operator()), editor.token())).at("/data");
        assertThat(row(menu(d, "vehicles_assets"), "Vehicles").at("/add/editable").asBoolean()).isFalse();
        assertThat(row(menu(d, "vehicles_assets"), "Vehicles").at("/view/editable").asBoolean()).isTrue();
        call("PUT", url(operator()), editor.token(), null,
                Map.of("permissionCodes", List.of("device.read", "device.create")))
                .andExpect(status().isForbidden());
        call("PUT", url(operator()), editor.token(), null, Map.of("permissionCodes", List.of("device.read")))
                .andExpect(status().isOk());
        assertThat(granted(editor.tenant(), "OPERATOR")).containsExactly("device.read");
    }

    @Test
    void theSafeFareAdminEditsTheSelectedTenant() throws Exception {
        Session tenantAdmin = session("ADMIN");
        PlatformSession platform = platform();
        call("PUT", url(operator()), platform.token(), tenantAdmin.tenantId(),
                Map.of("permissionCodes", List.of("device.read", "sensor.read")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.tenantId").value(tenantAdmin.tenantId()));
        assertThat(granted(tenantAdmin.tenant(), "OPERATOR")).containsExactly("device.read", "sensor.read");
    }

    @Test
    void theSafeFareAdminHasNoTenantInTheTokenAndPicksOnePerRequest() throws Exception {
        Session tenantAdmin = session("ADMIN");
        PlatformSession platform = platform();

        // Login: no tenant, platform menus included.
        JsonNode me = body(get_("/api/v1/me/permissions", platform.token()).andExpect(status().isOk())).at("/data");
        assertThat(me.at("/platform").asBoolean()).isTrue();
        assertThat(me.at("/tenantId").isNull()).isTrue();

        // Without a tenant the grid cannot be shown or saved.
        get_(url(operator()), platform.token()).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.extend.errorCode").value("TENANT_REQUIRED"));
        call("PUT", url(operator()), platform.token(), null, Map.of("permissionCodes", List.of("device.read")))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.extend.errorCode").value("TENANT_REQUIRED"));

        // The tenant list for the selector, then the grid of the chosen tenant (header or query parameter).
        JsonNode tenants = body(get_("/api/v1/platform/tenants?status=ACTIVE", platform.token())
                .andExpect(status().isOk())).at("/data");
        assertThat(tenants.findValuesAsText("id")).contains(String.valueOf(tenantAdmin.tenantId()));
        get_(url(operator()), platform.token(), tenantAdmin.tenantId()).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.tenantId").value(tenantAdmin.tenantId()))
                .andExpect(jsonPath("$.data.editable").value(true));
        get_(url(operator()) + "?tenantId=" + tenantAdmin.tenantId(), platform.token()).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.tenantId").value(tenantAdmin.tenantId()));

        // A tenant user cannot use another tenant's id.
        Session other = session("ADMIN");
        get_(url(operator()), other.token(), tenantAdmin.tenantId()).andExpect(status().isForbidden());
    }

    // ---- helpers ------------------------------------------------------------------------------------------

    private static JsonNode menu(JsonNode grid, String menuKey) {
        for (JsonNode m : grid.at("/menus")) {
            if (menuKey.equals(m.at("/menuKey").asText())) {
                return m;
            }
        }
        return MissingNode.getInstance();
    }

    private static JsonNode row(JsonNode menu, String label) {
        for (JsonNode r : menu.at("/resources")) {
            if (label.equals(r.at("/label").asText())) {
                return r;
            }
        }
        return MissingNode.getInstance();
    }

    private static Set<String> texts(JsonNode array) {
        List<String> list = new ArrayList<>();
        array.forEach(n -> list.add(n.asText()));
        return new TreeSet<>(list);
    }
}
