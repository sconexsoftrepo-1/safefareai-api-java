package com.safefare.fleet;

import com.fasterxml.jackson.databind.JsonNode;
import com.safefare.fleet.asset.Device;
import com.safefare.fleet.common.api.DataSourceInfo;
import com.safefare.fleet.support.OperationsTestBase;
import com.safefare.fleet.vendor.VendorResult;
import com.safefare.fleet.vendor.dto.VendorDtos;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletResponse;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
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
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Endpoints added for the features in the Excel sheets that had no API yet. */
class MissingApisIntegrationTest extends OperationsTestBase {

    @Test
    void assetTreeUsesVendor26AndSaysWhenVendorIsEmpty() throws Exception {
        Session admin = session("ADMIN");
        VendorDtos.Vehicle v = new VendorDtos.Vehicle(9901L, 8801L, "IT Tree Bus", null, 1, null, "13900009901", null, 4,
                null, 1, null, null, null, "2020-01-01 00:00:00", null, null, null, null, null, null, null, null, null, null, null);
        doReturn(VendorResult.success(List.of(new VendorDtos.GroupWithVehicles(8801L, "IT Tree Group", null, null, List.of(v))), null))
                .when(vendor).get(eq(admin.tenantId()), eq("/monitor/getUserDevice"), anyMap(), any());

        JsonNode data = data(getAs(admin.token(), "/api/v1/assets/tree").andExpect(status().isOk())
                .andExpect(jsonPath("$.extend.source").value("VENDOR")));
        assertThat(data.path("groupCount").asInt()).isEqualTo(1);
        assertThat(data.path("deviceCount").asInt()).isEqualTo(1);
        assertThat(data.path("expiredCount").asInt()).isEqualTo(1);
        assertThat(data.path("groups").get(0).path("devices").get(0).path("terminalNo").asText()).isEqualTo("13900009901");

        Session other = session("ADMIN");
        doReturn(VendorResult.success(List.of(), null))
                .when(vendor).get(eq(other.tenantId()), eq("/monitor/getUserDevice"), anyMap(), any());
        getAs(other.token(), "/api/v1/assets/tree").andExpect(status().isOk())
                .andExpect(jsonPath("$.msg").value(DataSourceInfo.NO_VENDOR_DATA));
    }

    @Test
    void alarmRulesCrudValidatesModes() throws Exception {
        Session admin = session("ADMIN");
        alarmType(990301, "IT Fatigue", (short) 4, (short) 1);
        Map<String, Object> body = new HashMap<>();
        body.put("name", "IT fatigue rule");
        body.put("handlingMode", "PROCESS");
        body.put("alarmTypeIds", List.of(990301));
        postAs(admin.token(), "/api/v1/alarm-rules", body).andExpect(status().isBadRequest()); // processMode missing

        body.put("processMode", "AUTO");
        body.put("autoOutcome", "TEST");
        JsonNode created = data(postAs(admin.token(), "/api/v1/alarm-rules", body).andExpect(status().isCreated()));
        long id = created.path("id").asLong();
        assertThat(created.path("alarmTypes").get(0).path("id").asInt()).isEqualTo(990301);
        postAs(admin.token(), "/api/v1/alarm-rules", body).andExpect(status().isConflict());

        body.put("handlingMode", "HIGH_PRIORITY");
        body.put("processMode", null);
        body.put("autoOutcome", null);
        putAs(admin.token(), "/api/v1/alarm-rules/" + id, body).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.handlingMode").value("HIGH_PRIORITY"));
        assertThat(data(getAs(admin.token(), "/api/v1/alarm-rules")).size()).isEqualTo(1);

        Session operator = session("OPERATOR");
        postAs(operator.token(), "/api/v1/alarm-rules", body).andExpect(status().isForbidden());
        send(delete("/api/v1/alarm-rules/" + id), admin.token(), null).andExpect(status().isOk());
        getAs(admin.token(), "/api/v1/alarm-rules/" + id).andExpect(status().isNotFound());
    }

    @Test
    void highPriorityStepsRunInOrderAndCloseTheAlert() throws Exception {
        Session admin = session("ADMIN");
        Device device = device(admin, "IT HP Truck");
        alarmType(990302, "IT Collision", (short) 2, (short) 1);
        long alarmId = alarm(admin, device.getId(), 990302, now().minus(1, ChronoUnit.HOURS), 1);

        postAs(admin.token(), "/api/v1/alerts/" + alarmId + "/high-priority-steps", Map.of("stepNo", 2))
                .andExpect(status().isConflict());
        postAs(admin.token(), "/api/v1/alerts/" + alarmId + "/high-priority-steps", Map.of("stepNo", 1, "note", "seen"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.handlingStatus").value("ACKNOWLEDGED"))
                .andExpect(jsonPath("$.data.nextStep").value(2));
        for (int step = 2; step <= 4; step++) {
            postAs(admin.token(), "/api/v1/alerts/" + alarmId + "/high-priority-steps", Map.of("stepNo", step))
                    .andExpect(status().isOk());
        }
        postAs(admin.token(), "/api/v1/alerts/" + alarmId + "/high-priority-steps", Map.of("stepNo", 5))
                .andExpect(status().isBadRequest());
        postAs(admin.token(), "/api/v1/alerts/" + alarmId + "/high-priority-steps",
                Map.of("stepNo", 5, "outcome", "CONFIRMED_ALARM"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.handlingStatus").value("RESOLVED"))
                .andExpect(jsonPath("$.data.completed").value(5));
        getAs(admin.token(), "/api/v1/alerts/" + alarmId + "/high-priority-steps").andExpect(status().isOk())
                .andExpect(jsonPath("$.data.steps[4].done").value(true));
    }

    @Test
    void maintenanceRemindersAndUpcomingExpiry() throws Exception {
        Session admin = session("ADMIN");
        Device device = device(admin, "IT Maint Van");
        jdbc.update("UPDATE dbo.devices SET expires_at = ? WHERE id = ?",
                java.sql.Timestamp.from(now().plus(5, ChronoUnit.DAYS)), device.getId());

        Map<String, Object> body = new HashMap<>();
        body.put("deviceId", device.getId());
        body.put("reminderType", "SERVICE");
        postAs(admin.token(), "/api/v1/maintenance-reminders", body).andExpect(status().isBadRequest());
        body.put("dueDate", LocalDate.now().plusDays(2).toString());
        long id = data(postAs(admin.token(), "/api/v1/maintenance-reminders", body).andExpect(status().isCreated()))
                .path("id").asLong();

        JsonNode upcoming = data(getAs(admin.token(), "/api/v1/maintenance-reminders/upcoming", "withinDays", "7"));
        assertThat(upcoming.findValuesAsText("kind")).contains("SERVICE", "SERVICE_EXPIRY");
        assertThat(data(getAs(admin.token(), "/api/v1/maintenance-reminders/upcoming", "withinDays", "3"))
                .findValuesAsText("kind")).containsExactly("SERVICE");

        postAs(admin.token(), "/api/v1/maintenance-reminders/" + id + "/complete", null)
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("DONE"));
        postAs(admin.token(), "/api/v1/maintenance-reminders/" + id + "/cancel", null).andExpect(status().isConflict());
    }

    @Test
    void pushTokensAuditLogAndExports() throws Exception {
        Session admin = session("ADMIN");
        String token = "it-token-" + System.nanoTime();
        postAs(admin.token(), "/api/v1/me/push-tokens", Map.of("platform", "ANDROID", "token", token))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.platform").value("ANDROID"));
        postAs(admin.token(), "/api/v1/me/push-tokens", Map.of("platform", "ANDROID", "token", token)).andExpect(status().isOk());
        assertThat(data(getAs(admin.token(), "/api/v1/me/push-tokens")).size()).isEqualTo(1);
        send(delete("/api/v1/me/push-tokens"), admin.token(), Map.of("token", token)).andExpect(status().isOk());

        Device device = device(admin, "IT Export Car");
        trip(admin, device.getId(), null, now().minus(2, ChronoUnit.DAYS), now().minus(2, ChronoUnit.DAYS).plusSeconds(3600), 12.5);

        MockHttpServletResponse csv = getAs(admin.token(), "/api/v1/reports/export", "type", "TRIPS", "format", "CSV")
                .andExpect(status().isOk()).andReturn().getResponse();
        assertThat(csv.getContentType()).startsWith("text/csv");
        assertThat(csv.getHeader("Content-Disposition")).contains("trips-report");
        assertThat(new String(csv.getContentAsByteArray(), StandardCharsets.UTF_8)).contains("IT Export Car", "12.5");
        byte[] xlsx = getAs(admin.token(), "/api/v1/reports/export", "type", "IDLE", "format", "XLSX")
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray();
        assertThat(new String(xlsx, 0, 2, StandardCharsets.US_ASCII)).isEqualTo("PK");
        byte[] pdf = getAs(admin.token(), "/api/v1/reports/export", "type", "TRIPS", "format", "PDF")
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray();
        assertThat(new String(pdf, 0, 4, StandardCharsets.US_ASCII)).isEqualTo("%PDF");
        getAs(admin.token(), "/api/v1/reports/export", "type", "PARKING", "format", "CSV").andExpect(status().isBadRequest());

        getAs(admin.token(), "/api/v1/reports/idle").andExpect(status().isOk())
                .andExpect(jsonPath("$.data.vehicles[0].deviceName").value("IT Export Car"));

        JsonNode audit = data(getAs(admin.token(), "/api/v1/audit-logs", "action", "LOGIN"));
        assertThat(audit.isArray()).isTrue();
        getAs(session("OPERATOR").token(), "/api/v1/audit-logs").andExpect(status().isForbidden());
    }

    @Test
    void reportSchedulesCanBeManagedAndRun() throws Exception {
        Session admin = session("ADMIN");
        Map<String, Object> body = new HashMap<>();
        body.put("name", "IT weekly trips");
        body.put("reportType", "TRIPS");
        body.put("format", "CSV");
        body.put("cronExpr", "every monday");
        body.put("periodDays", 7);
        body.put("recipients", List.of("owner@example.com"));
        postAs(admin.token(), "/api/v1/report-schedules", body).andExpect(status().isBadRequest());

        body.put("cronExpr", "0 0 6 * * MON");
        JsonNode created = data(postAs(admin.token(), "/api/v1/report-schedules", body).andExpect(status().isCreated()));
        long id = created.path("id").asLong();
        assertThat(created.path("nextRunAt").isTextual()).isTrue();

        getAs(admin.token(), "/api/v1/report-schedules/" + id).andExpect(status().isOk());
        String file = postAs(admin.token(), "/api/v1/report-schedules/" + id + "/run", null).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(file).contains("Device");
        assertThat(count("SELECT COUNT(*) FROM dbo.report_jobs WHERE schedule_id = ? AND status = 'DONE'", id)).isEqualTo(1);
        send(delete("/api/v1/report-schedules/" + id), admin.token(), null).andExpect(status().isOk());
    }

    @Test
    void heatmapFalsePositivesAndFleetHealth() throws Exception {
        Session admin = session("ADMIN");
        Device device = device(admin, "IT Heat Bus");
        alarmType(990303, "IT Phone", (short) 4, (short) 2);
        Instant t = now().minus(1, ChronoUnit.DAYS);
        long a1 = alarm(admin, device.getId(), 990303, t, 1);
        long a2 = alarm(admin, device.getId(), 990303, t.plusSeconds(60), 3);
        jdbc.update("UPDATE dbo.alarms SET lat = 17.3851, lon = 78.4867 WHERE id IN (?, ?)", a1, a2);
        postAs(admin.token(), "/api/v1/alerts/" + a2 + "/dismiss", Map.of()).andExpect(status().isOk());

        getAs(admin.token(), "/api/v1/safety/heatmap").andExpect(status().isOk())
                .andExpect(jsonPath("$.data.alarmCount").value(2))
                .andExpect(jsonPath("$.data.cells[0].count").value(2))
                .andExpect(jsonPath("$.data.cells[0].severeCount").value(1));
        getAs(admin.token(), "/api/v1/safety/false-positives").andExpect(status().isOk())
                .andExpect(jsonPath("$.data.falsePositives").value(1))
                .andExpect(jsonPath("$.data.byAlarmType[0].falsePositiveRate").value(1.0));

        latest(admin, device.getId(), 0, 10, now().minus(3, ChronoUnit.DAYS));
        JsonNode health = data(getAs(admin.token(), "/api/v1/dashboard/fleet-health"));
        assertThat(health.path("counts").path("OFFLINE_LONG").asInt()).isEqualTo(1);
        assertThat(health.path("counts").path("LOW_BATTERY").asInt()).isEqualTo(1);
        assertThat(health.path("healthyCount").asInt()).isZero();
    }

    @Test
    void statusCatalogListsTheNewSets() throws Exception {
        Session operator = session("OPERATOR");
        assertThat(data(getAs(operator.token(), "/api/v1/reference/statuses")).path("statusSets").findValuesAsText("name"))
                .contains("MAINTENANCE_REMINDER_STATUS", "ALARM_RULE_HANDLING_MODE", "HIGH_PRIORITY_STEP");
    }
}
