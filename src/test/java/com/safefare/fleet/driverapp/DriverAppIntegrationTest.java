package com.safefare.fleet.driverapp;

import com.fasterxml.jackson.databind.JsonNode;
import com.safefare.fleet.asset.Device;
import com.safefare.fleet.support.OperationsTestBase;
import com.safefare.fleet.workforce.WorkforceService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class DriverAppIntegrationTest extends OperationsTestBase {

    private Session owner;
    private Session me;
    private Device bus;
    private long driverId;

    @BeforeEach
    void fixtures() throws Exception {
        owner = session("FLEET OWNER");
        me = driverUser(owner, "meena");
        bus = device(owner, "TS11 EF 3001");
        driverId = driver(owner, "Meena Devi", me.user().getId(), LocalDate.now(ZoneOffset.UTC).plusYears(1));
        postAs(owner.token(), "/api/v1/drivers/" + driverId + "/assignments", map("deviceId", bus.getId())).andExpect(status().isCreated());
    }

    @Test
    void profileAndAssignmentOverview() throws Exception {
        getAs(me.token(), "/api/v1/driver/me").andExpect(status().isOk()).andExpect(jsonPath("$.data.id").value(driverId))
                .andExpect(jsonPath("$.data.currentAssignment.deviceId").value(bus.getId()));
        patchAs(me.token(), "/api/v1/driver/me", map("address", "Plot 4, Kukatpally", "emergencyContactName", "Raju",
                "emergencyContactPhone", "+91 98765 43210")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.address").value("Plot 4, Kukatpally"))
                .andExpect(jsonPath("$.data.licence.number").value("DL-Meena-Devi"));

        Instant start = now().plus(Duration.ofHours(1));
        postAs(owner.token(), "/api/v1/dispatches", map("driverId", driverId, "deviceId", bus.getId(), "title", "Airport drop",
                "scheduledStart", start.toString(), "scheduledEnd", start.plus(Duration.ofHours(2)).toString()))
                .andExpect(status().isCreated());
        getAs(me.token(), "/api/v1/driver/assignment").andExpect(status().isOk())
                .andExpect(jsonPath("$.data.currentVehicle.deviceName").value("TS11 EF 3001"))
                .andExpect(jsonPath("$.data.nextTrip.title").value("Airport drop"));
        getAs(me.token(), "/api/v1/notifications", "unreadOnly", "true").andExpect(jsonPath("$.total").value(1));

        Session unlinked = driverUser(owner, "nolink");
        getAs(unlinked.token(), "/api/v1/driver/me").andExpect(status().isForbidden());
        getAs(owner.token(), "/api/v1/driver/me").andExpect(status().isForbidden());
    }

    @Test
    void leaveRequestApprovalAndCancellation() throws Exception {
        LocalDate from = LocalDate.now(ZoneOffset.UTC).plusDays(10);
        Instant tripStart = from.atStartOfDay(ZoneOffset.UTC).toInstant().plus(Duration.ofHours(9));
        long dispatch = data(postAs(owner.token(), "/api/v1/dispatches", map("driverId", driverId, "deviceId", bus.getId(),
                "title", "Factory shift", "scheduledStart", tripStart.toString(),
                "scheduledEnd", tripStart.plus(Duration.ofHours(8)).toString()))).path("id").asLong();

        JsonNode leave = data(postAs(me.token(), "/api/v1/driver/leave-requests", map("leaveType", "ANNUAL",
                "startDate", from.toString(), "endDate", from.plusDays(2).toString(), "reason", "Wedding"))
                .andExpect(status().isCreated()));
        assertThat(leave.path("status").asText()).isEqualTo("PENDING");
        assertThat(leave.path("days").asInt()).isEqualTo(3);
        assertThat(leave.path("affectedDispatchIds").get(0).asLong()).isEqualTo(dispatch);
        postAs(me.token(), "/api/v1/driver/leave-requests", map("leaveType", "SICK", "startDate", from.plusDays(1).toString(),
                "endDate", from.plusDays(1).toString())).andExpect(status().isConflict());
        postAs(me.token(), "/api/v1/driver/leave-requests", map("leaveType", "HOLIDAY", "startDate", from.toString(),
                "endDate", from.toString())).andExpect(status().isBadRequest());

        long id = leave.path("id").asLong();
        getAs(owner.token(), "/api/v1/leave-requests", "status", "PENDING").andExpect(jsonPath("$.total").value(1));
        postAs(me.token(), "/api/v1/leave-requests/" + id + "/approve", null).andExpect(status().isForbidden());
        postAs(owner.token(), "/api/v1/leave-requests/" + id + "/approve", map("note", "Enjoy"))
                .andExpect(jsonPath("$.data.status").value("APPROVED"))
                .andExpect(jsonPath("$.data.decidedBy").value(owner.user().getId()));
        assertThat(count("SELECT COUNT(*) FROM dbo.notifications WHERE user_id = ? AND type = 'LEAVE'", me.user().getId())).isEqualTo(1);
        getAs(owner.token(), "/api/v1/dispatches/" + dispatch + "/verification")
                .andExpect(jsonPath("$.data.ready").value(false));

        getAs(owner.token(), "/api/v1/drivers/availability", "date", from.toString()).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.counts.ON_LEAVE").value(1))
                .andExpect(jsonPath("$.data.drivers[0].leaveType").value("ANNUAL"));

        postAs(me.token(), "/api/v1/driver/leave-requests/" + id + "/cancel", null)
                .andExpect(jsonPath("$.data.status").value("CANCELLED"));
        postAs(owner.token(), "/api/v1/leave-requests/" + id + "/reject", null).andExpect(status().isConflict());
        getAs(me.token(), "/api/v1/driver/leave-requests").andExpect(jsonPath("$.total").value(1));
    }

    @Test
    void shiftsWorkingHoursAndReadinessChecklist() throws Exception {
        getAs(me.token(), "/api/v1/driver/shifts/current").andExpect(jsonPath("$.data").doesNotExist());
        postAs(me.token(), "/api/v1/driver/shifts/end", null).andExpect(status().isConflict());
        postAs(me.token(), "/api/v1/driver/shifts/start", map("odometerKm", 12000, "lat", 17.44, "lon", 78.38))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.data.deviceId").value(bus.getId()))
                .andExpect(jsonPath("$.data.open").value(true));
        postAs(me.token(), "/api/v1/driver/shifts/start", null).andExpect(status().isConflict());
        getAs(owner.token(), "/api/v1/drivers/availability").andExpect(jsonPath("$.data.drivers[0].status").value("ON_SHIFT"));

        List<Map<String, Object>> items = new ArrayList<>();
        WorkforceService.CHECKLIST.forEach(i -> items.add(map("key", i.key(), "passed", !i.key().equals("FIRST_AID"))));
        postAs(me.token(), "/api/v1/driver/checklists", map("items", items.subList(0, 3))).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.msg").value(org.hamcrest.Matchers.containsString("Missing checklist items")));
        JsonNode checklist = data(postAs(me.token(), "/api/v1/driver/checklists", map("items", items, "note", "Kit missing"))
                .andExpect(status().isCreated()));
        assertThat(checklist.path("allPassed").asBoolean()).isFalse();
        assertThat(checklist.path("failedCount").asInt()).isEqualTo(1);
        assertThat(checklist.path("criticalFailed").asBoolean()).as("first-aid kit is not critical").isFalse();
        assertThat(checklist.path("shiftId").isNumber()).isTrue();
        assertThat(checklist.path("deviceId").asLong()).isEqualTo(bus.getId());
        getAs(owner.token(), "/api/v1/checklists", "driverId", String.valueOf(driverId)).andExpect(jsonPath("$.total").value(1));
        getAs(me.token(), "/api/v1/driver/checklist-template").andExpect(jsonPath("$.total").value(WorkforceService.CHECKLIST.size()));

        postAs(me.token(), "/api/v1/driver/shifts/end", map("odometerKm", 11000)).andExpect(status().isBadRequest());
        postAs(me.token(), "/api/v1/driver/shifts/end", map("odometerKm", 12085.5, "note", "Done"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.open").value(false))
                .andExpect(jsonPath("$.data.distanceKm").value(85.5));
        getAs(me.token(), "/api/v1/driver/working-hours").andExpect(jsonPath("$.data.summary.shiftCount").value(1))
                .andExpect(jsonPath("$.data.current").doesNotExist());
        getAs(owner.token(), "/api/v1/shifts", "driverId", String.valueOf(driverId)).andExpect(jsonPath("$.total").value(1));
        getAs(me.token(), "/api/v1/driver/safety-score").andExpect(jsonPath("$.data.score.score").value(100.0));
        getAs(me.token(), "/api/v1/driver/safety-events").andExpect(jsonPath("$.total").value(0));
    }
}
