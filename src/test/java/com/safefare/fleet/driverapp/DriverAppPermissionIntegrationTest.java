package com.safefare.fleet.driverapp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.MissingNode;
import com.safefare.fleet.support.RbacTestSupport;
import com.safefare.fleet.tenant.Tenant;
import com.safefare.fleet.user.User;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Granular driver-app permissions: the grid cells, saving them, login menus and enforcement on /api/v1/driver/**. */
class DriverAppPermissionIntegrationTest extends RbacTestSupport {

    private static final String ALL = "/api/v1/roles/%d/menu-permissions";
    private static final String UNLINKED = "not linked to a driver profile";

    private String grid() {
        return ALL.formatted(role("DRIVER").getId());
    }

    @Test
    void everyDriverMenuHasItsOwnCellsAndDriverAppStaysTheModuleCheckbox() throws Exception {
        Session admin = session("ADMIN");
        grant(admin.tenant(), "DRIVER", "driver.app", "own.data.read", "driver.app.work.read");

        JsonNode d = body(get_(grid(), admin.token()).andExpect(status().isOk())).at("/data");
        for (String key : List.of("my_work", "my_shifts", "my_leave", "shift_checklist", "my_safety", "my_profile")) {
            JsonNode access = menu(d, key).at("/access");
            assertThat(access.at("/permissionCode").asText()).as(key).isEqualTo("driver.app");
            assertThat(access.at("/granted").asBoolean()).as(key).isTrue();
            assertThat(access.at("/editable").asBoolean()).as("nobody holds driver.app: " + key).isFalse();
            assertThat(menu(d, key).at("/resources").get(0).at("/view/permissionCode").asText()).as(key)
                    .startsWith("driver.app.");
            for (JsonNode r : menu(d, key).at("/resources")) {
                assertThat(r.at("/delete").isNull()).as("no driver-app operation deletes: " + key).isTrue();
            }
        }
        JsonNode work = row(menu(d, "my_work"), "My work");
        assertThat(work.at("/view/granted").asBoolean()).isTrue();
        assertThat(work.at("/view/editable").asBoolean()).isTrue();
        assertThat(work.at("/add").isNull()).isTrue();
        assertThat(row(menu(d, "my_work"), "Trip swap requests").at("/add/permissionCode").asText())
                .isEqualTo("driver.app.swap.create");
        assertThat(row(menu(d, "my_work"), "Accept or decline trips").at("/actions/0/permissionCode").asText())
                .isEqualTo("driver.app.work.respond");

        JsonNode shifts = row(menu(d, "my_shifts"), "My shifts");
        assertThat(shifts.at("/add/permissionCode").asText()).isEqualTo("driver.app.shift.start");
        assertThat(shifts.at("/edit/permissionCode").asText()).isEqualTo("driver.app.shift.end");
        assertThat(shifts.at("/add/granted").asBoolean()).isFalse();
        assertThat(shifts.at("/add/editable").asBoolean()).isTrue();

        JsonNode profile = row(menu(d, "my_profile"), "My profile");
        assertThat(profile.at("/add").isNull()).isTrue();
        assertThat(profile.at("/edit/permissionCode").asText()).isEqualTo("driver.app.profile.update");
        assertThat(row(menu(d, "my_safety"), "My safety").at("/edit").isNull()).isTrue();
    }

    @Test
    void cellsAreEditableIndependentlyOfEachOther() throws Exception {
        // Holds only the View of My shifts and the right to edit roles: Add and Edit must not follow View.
        Session s = sessionWith("VIEWER", "role.permission.read", "driver.app.shift.read");
        JsonNode shifts = row(menu(body(get_(grid(), s.token()).andExpect(status().isOk())).at("/data"), "my_shifts"),
                "My shifts");
        assertThat(shifts.at("/view/editable").asBoolean()).isFalse(); // no role.permission.update

        Session editor = sessionWith("VIEWER", "role.permission.read", "role.permission.update", "driver.app.shift.read");
        shifts = row(menu(body(get_(grid(), editor.token()).andExpect(status().isOk())).at("/data"), "my_shifts"), "My shifts");
        assertThat(shifts.at("/view/editable").asBoolean()).isTrue();
        assertThat(shifts.at("/add/editable").asBoolean()).isFalse();
        assertThat(shifts.at("/edit/editable").asBoolean()).isFalse();
    }

    @Test
    void savingChangesOneCellInOneTenantAndTheNextLoginFollows() throws Exception {
        Session a = session("ADMIN");
        Session b = session("ADMIN");
        User driver = user(a.tenant(), "DRIVER", "d1@" + a.tenant().getCode().toLowerCase() + ".test");
        user(b.tenant(), "DRIVER", "d2@" + b.tenant().getCode().toLowerCase() + ".test");

        List<String> codes = new ArrayList<>(granted(a.tenant(), "DRIVER"));
        codes.remove("own.data.read"); // not a grid code
        codes.remove("driver.app.leave.create");
        codes.remove("driver.app.safety.read");
        JsonNode saved = body(call("PUT", grid(), a.token(), null, Map.of("permissionCodes", codes))
                .andExpect(status().isOk())).at("/data");
        JsonNode leave = row(menu(saved, "my_leave"), "My leave");
        assertThat(leave.at("/view/granted").asBoolean()).isTrue();
        assertThat(leave.at("/add/granted").asBoolean()).isFalse();

        // Re-reading the grid confirms the save; the other tenant did not change.
        JsonNode reread = body(get_(grid(), a.token()).andExpect(status().isOk())).at("/data");
        assertThat(row(menu(reread, "my_leave"), "My leave").at("/add/granted").asBoolean()).isFalse();
        assertThat(granted(a.tenant(), "DRIVER")).doesNotContain("driver.app.leave.create").contains("own.data.read");
        assertThat(granted(b.tenant(), "DRIVER")).contains("driver.app.leave.create", "driver.app.safety.read");

        JsonNode menus = login(a.tenant(), driver);
        Set<String> keys = keys(menus);
        assertThat(keys).contains("my_work", "my_leave", "my_profile").doesNotContain("my_safety"); // View removed: hidden
        JsonNode myLeave = find(menus, "my_leave");
        assertThat(myLeave.at("/resources/0/read").asBoolean()).isTrue();
        assertThat(myLeave.at("/resources/0/create").asBoolean()).isFalse();
        assertThat(myLeave.at("/resources/0/delete").isNull()).isTrue();
        assertThat(myLeave.at("/operations").toString()).contains("driver.app.leave.cancel");
    }

    @Test
    void administratorsAssignTheCodesButNeverSeeDriverScreensOrOpenTheDriverApi() throws Exception {
        Session admin = session("ADMIN");
        JsonNode me = body(get_("/api/v1/me/permissions", admin.token()).andExpect(status().isOk())).at("/data");
        assertThat(me.at("/permissions").toString()).contains("driver.app.work.read");
        assertThat(keys(me.at("/screens"))).doesNotContain("my_work", "my_leave", "my_profile");
        get_("/api/v1/driver/me", admin.token()).andExpect(status().isForbidden());
    }

    @Test
    void everyEndpointNeedsItsOwnCode() throws Exception {
        record Call(String method, String url, String code, Map<String, Object> body) {
            Call(String method, String url, String code) {
                this(method, url, code, Map.of());
            }
        }
        // Bean validation runs before the permission check, so a body must be valid to reach it.
        Map<String, Object> leave = Map.of("leaveType", "CASUAL", "startDate", "2099-01-01", "endDate", "2099-01-02");
        List<Call> calls = List.of(
                new Call("GET", "/api/v1/driver/me", "driver.app.profile.read"),
                new Call("PATCH", "/api/v1/driver/me", "driver.app.profile.update"),
                new Call("GET", "/api/v1/driver/assignment", "driver.app.work.read"),
                new Call("GET", "/api/v1/driver/dispatches", "driver.app.work.read"),
                new Call("GET", "/api/v1/driver/shifts/current", "driver.app.shift.read"),
                new Call("POST", "/api/v1/driver/shifts/end", "driver.app.shift.end"),
                new Call("GET", "/api/v1/driver/leave-requests", "driver.app.leave.read"),
                new Call("POST", "/api/v1/driver/leave-requests", "driver.app.leave.create", leave),
                new Call("POST", "/api/v1/driver/leave-requests/1/cancel", "driver.app.leave.cancel"),
                new Call("POST", "/api/v1/driver/dispatches/1/accept", "driver.app.work.respond"),
                new Call("POST", "/api/v1/driver/dispatches/1/decline", "driver.app.work.respond"),
                new Call("POST", "/api/v1/driver/dispatches/1/start", "driver.app.work.execute"),
                new Call("POST", "/api/v1/driver/dispatches/1/complete", "driver.app.work.execute"),
                new Call("POST", "/api/v1/driver/dispatches/1/arrival/not-yet", "driver.app.work.execute"),
                new Call("GET", "/api/v1/driver/dispatches/1/journey", "driver.app.work.read"),
                new Call("PUT", "/api/v1/driver/dispatches/1/stops/1", "driver.app.work.execute",
                        Map.of("status", "REJECTED")),
                new Call("POST", "/api/v1/driver/shifts/start", "driver.app.shift.start"),
                new Call("GET", "/api/v1/driver/safety-score", "driver.app.safety.read"),
                new Call("GET", "/api/v1/driver/checklist-template", "driver.app.checklist.read"));
        for (Call c : calls) {
            Session noCode = sessionWith("DRIVER", "own.data.read", "driver.app");
            Session noApp = sessionWith("DRIVER", "own.data.read", c.code()); // the code alone is not enough
            for (Session refused : List.of(noCode, noApp)) {
                var denied = call(c.method(), c.url(), refused.token(), null, c.body()).andReturn().getResponse();
                assertThat(denied.getStatus()).as(c.url()).isEqualTo(403);
                assertThat(denied.getContentAsString()).as(c.url()).doesNotContain(UNLINKED);
            }

            Session allowed = sessionWith("DRIVER", "own.data.read", "driver.app", c.code());
            var response = call(c.method(), c.url(), allowed.token(), null, c.body()).andReturn().getResponse();
            // Past the rule: these users have no driver profile, so a 403 here can only be that check.
            assertThat(response.getStatus() != 403 || response.getContentAsString().contains(UNLINKED)).as(c.url()).isTrue();
        }
    }

    // ---- helpers ------------------------------------------------------------------------------------------------

    private JsonNode login(Tenant tenant, User user) throws Exception {
        return body(postJson("/api/v1/auth/login", null,
                Map.of("tenantCode", tenant.getCode(), "login", user.getEmail(), "password", PASSWORD))
                .andExpect(status().isOk())).at("/data/menus");
    }

    private static Set<String> keys(JsonNode menus) {
        Set<String> keys = new LinkedHashSet<>();
        menus.forEach(m -> keys.add(m.at("/menuKey").asText()));
        return keys;
    }

    private static JsonNode find(JsonNode menus, String key) {
        for (JsonNode m : menus) {
            if (key.equals(m.at("/menuKey").asText())) {
                return m;
            }
        }
        return MissingNode.getInstance();
    }

    private static JsonNode menu(JsonNode grid, String key) {
        return find(grid.at("/menus"), key);
    }

    private static JsonNode row(JsonNode menu, String label) {
        for (JsonNode r : menu.at("/resources")) {
            if (label.equals(r.at("/label").asText())) {
                return r;
            }
        }
        return MissingNode.getInstance();
    }
}
