package com.safefare.fleet;

import com.fasterxml.jackson.databind.JsonNode;
import com.safefare.fleet.asset.Device;
import com.safefare.fleet.common.api.DataSourceInfo;
import com.safefare.fleet.support.OperationsTestBase;
import com.safefare.fleet.vendor.VendorResult;
import com.safefare.fleet.vendor.dto.VendorDtos;
import org.junit.jupiter.api.Test;

import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Contract items requested by the frontend review: OpenAPI accuracy, status catalog, trip writes, vendor-empty message. */
class ApiContractIntegrationTest extends OperationsTestBase {

    @Test
    void openApiExemptsLoginAndDocumentsErrorsAndPermissions() throws Exception {
        JsonNode doc = json.readTree(mvc.perform(get("/v3/api-docs")).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString());
        JsonNode paths = doc.path("paths");

        JsonNode login = paths.path("/api/v1/auth/login").path("post");
        assertThat(login.path("security").isArray()).isTrue();
        assertThat(login.path("security")).isEmpty();
        assertThat(login.path("responses").has("401")).isTrue();
        assertThat(paths.path("/api/v1/auth/refresh").path("post").path("security")).isEmpty();
        // logout keeps the global bearer requirement
        assertThat(paths.path("/api/v1/auth/logout").path("post").has("security")).isFalse();
        assertThat(paths.path("/api/v1/auth/logout").path("post").path("responses").has("401")).isTrue();

        JsonNode tripGet = paths.path("/api/v1/trips/{id}").path("get");
        assertThat(tripGet.path("responses").has("404")).isTrue();
        assertThat(tripGet.path("responses").path("404").path("content").path("application/json").path("schema")
                .path("$ref").asText()).endsWith("/ErrorResponse");
        assertThat(tripGet.path("x-required-permission").asText()).isEqualTo("track.read");
        assertThat(paths.path("/api/v1/trips").path("post").path("x-required-permission").asText()).isEqualTo("trip.create");
        assertThat(paths.path("/api/v1/trips").path("post").path("responses").has("409")).isTrue();
        assertThat(doc.path("components").path("schemas").path("ErrorResponse").path("properties").has("extend")).isTrue();
    }

    @Test
    void statusCatalogListsValuesAndTransitions() throws Exception {
        Session operator = session("OPERATOR");
        JsonNode data = data(getAs(operator.token(), "/api/v1/reference/statuses").andExpect(status().isOk()));
        List<String> names = data.path("statusSets").findValuesAsText("name");
        assertThat(names).contains("DISPATCH_STATUS", "LEAVE_STATUS", "SWAP_STATUS", "DRIVER_STATUS",
                "ALERT_HANDLING_STATUS", "NOTIFICATION_TYPE");
        assertThat(data.path("conventions").path("timeRanges").asText()).contains("[from, to)");
    }

    @Test
    void tripsCanBeCreatedEditedAndDeletedWithTripPermissions() throws Exception {
        Session admin = session("ADMIN");
        Device device = device(admin, "IT Trip Van");
        Map<String, Object> body = new HashMap<>();
        body.put("deviceId", device.getId());
        body.put("startTime", now().minus(3, ChronoUnit.HOURS).toString());
        body.put("endTime", now().minus(2, ChronoUnit.HOURS).toString());
        body.put("distanceKm", 42.5);

        JsonNode created = data(postAs(admin.token(), "/api/v1/trips", body).andExpect(status().isCreated()));
        long id = created.path("trip").path("id").asLong();
        assertThat(created.path("trip").path("distanceKm").decimalValue()).isEqualByComparingTo("42.5");

        postAs(admin.token(), "/api/v1/trips", body).andExpect(status().isConflict());

        body.put("distanceKm", 50);
        body.remove("endTime");
        JsonNode updated = data(putAs(admin.token(), "/api/v1/trips/" + id, body).andExpect(status().isOk()));
        assertThat(updated.path("trip").path("inProgress").asBoolean()).isTrue();

        body.put("endTime", now().minus(4, ChronoUnit.HOURS).toString());
        putAs(admin.token(), "/api/v1/trips/" + id, body).andExpect(status().isBadRequest());

        Session operator = session("OPERATOR");
        postAs(operator.token(), "/api/v1/trips", body).andExpect(status().isForbidden());

        send(delete("/api/v1/trips/" + id), admin.token(), null).andExpect(status().isOk());
        getAs(admin.token(), "/api/v1/trips/" + id).andExpect(status().isNotFound());
    }

    @Test
    void commandDetailRefreshWorksForLegacyCommandTypes() throws Exception {
        Session admin = session("ADMIN");
        Device device = device(admin, "IT Legacy Cmd");
        long commandId = jdbc.queryForObject("""
                INSERT INTO dbo.commands (tenant_id, command_type, vendor_endpoint, target_count, status)
                OUTPUT inserted.id VALUES (?, 'INSTANT_SHOT', '/command/instantShot', 1, 'SENT')
                """, Long.class, admin.tenantId());
        jdbc.update("""
                INSERT INTO dbo.command_targets (tenant_id, command_id, device_id, terminal_no, vendor_command_no, status, sent_at)
                VALUES (?, ?, ?, ?, 'IT-LEGACY-1', 'SENT', SYSUTCDATETIME())
                """, admin.tenantId(), commandId, device.getId(), device.getTerminalNo());
        doReturn(VendorResult.success(new VendorDtos.CommandResult("IT-LEGACY-1", "SUCCESS", null, 1, null, null, null), null))
                .when(vendor).get(eq(admin.tenantId()), eq("/command/getResult"), anyMap(), any());

        getAs(admin.token(), "/api/v1/commands/" + commandId).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("SUCCESS"))
                .andExpect(jsonPath("$.data.section").doesNotExist());
        getAs(admin.token(), "/api/v1/commands/" + commandId, "refresh", "false").andExpect(status().isOk());
    }

    @Test
    void emptyVendorAnswerSaysNoDataFromVendor() throws Exception {
        Session admin = session("ADMIN");
        doReturn(VendorResult.success(List.of(), null))
                .when(vendor).get(eq(admin.tenantId()), eq("/vehicle/getChildVehicle"), anyMap(), any());

        getAs(admin.token(), "/api/v1/devices").andExpect(status().isOk())
                .andExpect(jsonPath("$.msg").value(DataSourceInfo.NO_VENDOR_DATA))
                .andExpect(jsonPath("$.extend.message").value(DataSourceInfo.NO_VENDOR_DATA))
                .andExpect(jsonPath("$.extend.fallbackReason").value("VENDOR_EMPTY"))
                .andExpect(jsonPath("$.data").isEmpty());
    }
}
