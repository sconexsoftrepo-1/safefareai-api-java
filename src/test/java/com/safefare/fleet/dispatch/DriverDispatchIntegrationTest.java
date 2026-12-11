package com.safefare.fleet.dispatch;

import com.fasterxml.jackson.databind.JsonNode;
import com.safefare.fleet.asset.Device;
import com.safefare.fleet.support.OperationsTestBase;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class DriverDispatchIntegrationTest extends OperationsTestBase {

    private Session owner;
    private Session driverLogin;
    private Device bus1;
    private Device bus2;
    private long ravi;
    private long sita;

    @BeforeEach
    void fixtures() throws Exception {
        owner = session("FLEET OWNER");
        driverLogin = driverUser(owner, "ravi");
        bus1 = device(owner, "TS09 AB 1001");
        bus2 = device(owner, "TS09 AB 1002");
        ravi = driver(owner, "Ravi Kumar", driverLogin.user().getId(), LocalDate.now(ZoneOffset.UTC).plusYears(2));
        sita = driver(owner, "Sita Rao", null, LocalDate.now(ZoneOffset.UTC).plusYears(2));
    }

    private Object dispatchBody(long driverId, long deviceId, Instant start, Instant end) {
        return map("driverId", driverId, "deviceId", deviceId, "title", "School run", "origin", "Depot",
                "destination", "Campus", "reportingTime", start.minus(Duration.ofMinutes(30)).toString(),
                "scheduledStart", start.toString(), "scheduledEnd", end.toString());
    }

    // ---- drivers ------------------------------------------------------------------------------------

    @Test
    void driverCrudLicenceExpiryAndValidation() throws Exception {
        long expiring = driver(owner, "Old Licence", null, LocalDate.now(ZoneOffset.UTC).plusDays(10));
        getAs(owner.token(), "/api/v1/drivers", "keyword", "ravi").andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(1))
                .andExpect(jsonPath("$.data[0].userId").value(driverLogin.user().getId()))
                .andExpect(jsonPath("$.data[0].licence.status").value("VALID"));
        getAs(owner.token(), "/api/v1/drivers/licence-expiries", "withinDays", "30").andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(1))
                .andExpect(jsonPath("$.data[0].id").value(expiring))
                .andExpect(jsonPath("$.data[0].licence.status").value("EXPIRING"));

        putAs(owner.token(), "/api/v1/drivers/" + sita, map("name", "Sita R", "status", "INACTIVE", "gender", "F"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("INACTIVE"))
                .andExpect(jsonPath("$.data.licence.status").value("MISSING"));
        postAs(owner.token(), "/api/v1/drivers", map("name", "")).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.extend.errorCode").value("VALIDATION_FAILED"));
        postAs(owner.token(), "/api/v1/drivers", map("name", "Dup", "userId", driverLogin.user().getId()))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.extend.errorCode").value("DUPLICATE"));

        send(delete("/api/v1/drivers/" + expiring), owner.token(), null).andExpect(status().isOk());
        getAs(owner.token(), "/api/v1/drivers/" + expiring).andExpect(status().isNotFound());
        getAs(driverLogin.token(), "/api/v1/drivers").andExpect(status().isForbidden());
    }

    @Test
    void vehicleAssignmentOverlapsAreRejectedUnlessReplaced() throws Exception {
        JsonNode a = data(postAs(owner.token(), "/api/v1/drivers/" + ravi + "/assignments", map("deviceId", bus1.getId()))
                .andExpect(status().isCreated()));
        assertThat(a.path("active").asBoolean()).isTrue();
        postAs(owner.token(), "/api/v1/drivers/" + ravi + "/assignments", map("deviceId", bus1.getId()))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.data.id").value(a.path("id").asLong()));

        postAs(owner.token(), "/api/v1/drivers/" + sita + "/assignments", map("deviceId", bus1.getId()))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.extend.errorCode").value("OPERATION_NOT_ALLOWED"));
        postAs(owner.token(), "/api/v1/drivers/" + sita + "/assignments", map("deviceId", bus1.getId(), "replaceCurrent", true))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.data.driverId").value(sita));
        getAs(owner.token(), "/api/v1/devices/" + bus1.getId() + "/driver-assignments").andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(2))
                .andExpect(jsonPath("$.data[0].driverId").value(sita)).andExpect(jsonPath("$.data[0].active").value(true))
                .andExpect(jsonPath("$.data[1].active").value(false));
        getAs(owner.token(), "/api/v1/drivers/" + sita).andExpect(jsonPath("$.data.currentAssignment.deviceId").value(bus1.getId()));

        long current = data(getAs(owner.token(), "/api/v1/drivers/" + sita + "/assignments")).get(0).path("id").asLong();
        postAs(owner.token(), "/api/v1/drivers/" + sita + "/assignments/" + current + "/end", null)
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.active").value(false));
    }

    // ---- dispatch -----------------------------------------------------------------------------------

    @Test
    void driverCanAcceptADispatchCreatedBySafeFareAdmin() throws Exception {
        PlatformSession p = platform();
        Instant start = day(3).plus(Duration.ofHours(8));
        long id = data(postAs(p.token(), "/api/v1/dispatches?tenantId=" + owner.tenant().getId(),
                dispatchBody(ravi, bus2.getId(), start, start.plus(Duration.ofHours(2))))
                .andExpect(status().isCreated())).path("id").asLong();
        assertThat(count("SELECT COUNT(*) FROM dbo.dispatches WHERE id = ? AND tenant_id = ? AND created_by = ?",
                id, owner.tenant().getId(), p.user().getId())).isEqualTo(1);

        // The creator (no tenant) is not notified; before the fix this insert broke the driver's accept.
        postAs(driverLogin.token(), "/api/v1/driver/dispatches/" + id + "/accept", null)
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("ACCEPTED"));
        assertThat(count("SELECT COUNT(*) FROM dbo.notifications WHERE user_id = ?", p.user().getId())).isZero();
    }

    @Test
    void dispatchLifecycleWithDriverAcceptance() throws Exception {
        Instant start = day(2).plus(Duration.ofHours(8));
        Instant end = start.plus(Duration.ofHours(3));
        JsonNode d = data(postAs(owner.token(), "/api/v1/dispatches", dispatchBody(ravi, bus1.getId(), start, end))
                .andExpect(status().isCreated()));
        long id = d.path("id").asLong();
        assertThat(d.path("status").asText()).isEqualTo("ASSIGNED");
        assertThat(count("SELECT COUNT(*) FROM dbo.notifications WHERE user_id = ? AND type = 'DISPATCH'",
                driverLogin.user().getId())).isEqualTo(1);

        getAs(driverLogin.token(), "/api/v1/driver/dispatches", "from", day(0).toString(), "to", day(5).toString())
                .andExpect(status().isOk()).andExpect(jsonPath("$.total").value(1)).andExpect(jsonPath("$.data[0].id").value(id));
        postAs(driverLogin.token(), "/api/v1/driver/dispatches/" + id + "/start", null).andExpect(status().isConflict());
        postAs(driverLogin.token(), "/api/v1/driver/dispatches/" + id + "/accept", null)
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("ACCEPTED"));

        JsonNode verification = data(getAs(owner.token(), "/api/v1/dispatches/" + id + "/verification").andExpect(status().isOk()));
        assertThat(verification.path("ready").asBoolean()).isTrue();
        assertThat(check(verification.path("checks"), "DRIVER_ACCEPTED").path("passed").asBoolean()).isTrue();
        assertThat(check(verification.path("checks"), "READINESS_CHECKLIST").path("passed").asBoolean()).isFalse();
        assertThat(check(verification.path("checks"), "VEHICLE_ONLINE").path("severity").asText()).isEqualTo("WARNING");

        postAs(driverLogin.token(), "/api/v1/driver/dispatches/" + id + "/start", null).andExpect(status().isConflict());
        postAs(driverLogin.token(), "/api/v1/driver/shifts/start", null).andExpect(status().isCreated());
        postAs(driverLogin.token(), "/api/v1/driver/dispatches/" + id + "/start", null)
                .andExpect(jsonPath("$.data.status").value("IN_PROGRESS")).andExpect(jsonPath("$.data.startedAt").isNotEmpty())
                .andExpect(jsonPath("$.data.shiftId").isNumber());
        postAs(driverLogin.token(), "/api/v1/driver/dispatches/" + id + "/complete", null)
                .andExpect(jsonPath("$.data.status").value("COMPLETED"));
        assertThat(count("SELECT COUNT(*) FROM dbo.notifications WHERE user_id = ? AND type = 'DISPATCH'",
                owner.user().getId())).as("owner told about accept, start, complete").isEqualTo(3);
        postAs(owner.token(), "/api/v1/dispatches/" + id + "/cancel", map("reason", "late")).andExpect(status().isConflict());
    }

    @Test
    void conflictsBlockDoubleBookingAndApprovedLeave() throws Exception {
        Instant start = day(3).plus(Duration.ofHours(9));
        Instant end = start.plus(Duration.ofHours(4));
        postAs(owner.token(), "/api/v1/dispatches", dispatchBody(ravi, bus1.getId(), start, end)).andExpect(status().isCreated());

        postAs(owner.token(), "/api/v1/dispatches", dispatchBody(ravi, bus2.getId(), start.plus(Duration.ofHours(1)),
                end.plus(Duration.ofHours(1)))).andExpect(status().isConflict())
                .andExpect(jsonPath("$.msg").value(org.hamcrest.Matchers.containsString("DRIVER_DOUBLE_BOOKED")));
        JsonNode check = data(postAs(owner.token(), "/api/v1/dispatches/check",
                dispatchBody(sita, bus1.getId(), start, end)).andExpect(status().isOk()));
        assertThat(check.path("ok").asBoolean()).isFalse();
        assertThat(codes(check.path("conflicts"))).contains("VEHICLE_DOUBLE_BOOKED");

        LocalDate leaveDay = LocalDate.ofInstant(day(4), ZoneOffset.UTC);
        long leave = data(postAs(owner.token(), "/api/v1/leave-requests", map("driverId", sita, "leaveType", "SICK",
                "startDate", leaveDay.toString(), "endDate", leaveDay.toString())).andExpect(status().isCreated())).path("id").asLong();
        Instant leaveStart = day(4).plus(Duration.ofHours(8));
        JsonNode pending = data(postAs(owner.token(), "/api/v1/dispatches/check",
                dispatchBody(sita, bus2.getId(), leaveStart, leaveStart.plus(Duration.ofHours(2)))));
        assertThat(pending.path("ok").asBoolean()).as("pending leave only warns").isTrue();
        assertThat(codes(pending.path("conflicts"))).contains("LEAVE_PENDING");
        postAs(owner.token(), "/api/v1/leave-requests/" + leave + "/approve", null).andExpect(status().isOk());
        postAs(owner.token(), "/api/v1/dispatches", dispatchBody(sita, bus2.getId(), leaveStart, leaveStart.plus(Duration.ofHours(2))))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.msg").value(org.hamcrest.Matchers.containsString("DRIVER_ON_LEAVE")));

        postAs(owner.token(), "/api/v1/dispatches", dispatchBody(sita, bus2.getId(), end, start)).andExpect(status().isBadRequest());
        getAs(owner.token(), "/api/v1/dispatches/conflicts", "from", day(0).toString(), "to", day(10).toString())
                .andExpect(status().isOk());
    }

    @Test
    void driverSwapRequestIsApprovedAndReassigns() throws Exception {
        Instant start = day(5).plus(Duration.ofHours(7));
        long id = data(postAs(owner.token(), "/api/v1/dispatches", dispatchBody(ravi, bus1.getId(), start,
                start.plus(Duration.ofHours(2))))).path("id").asLong();

        JsonNode swap = data(postAs(driverLogin.token(), "/api/v1/driver/dispatches/" + id + "/swap-requests",
                map("reason", "Family function")).andExpect(status().isCreated()));
        assertThat(swap.path("status").asText()).isEqualTo("PENDING");
        postAs(driverLogin.token(), "/api/v1/driver/dispatches/" + id + "/swap-requests", map("reason", "again"))
                .andExpect(status().isConflict());
        getAs(owner.token(), "/api/v1/swap-requests", "status", "PENDING").andExpect(jsonPath("$.total").value(1));
        getAs(owner.token(), "/api/v1/dispatches/" + id).andExpect(jsonPath("$.data.pendingSwapRequestId").value(swap.path("id").asLong()));

        postAs(owner.token(), "/api/v1/swap-requests/" + swap.path("id").asLong() + "/approve", null)
                .andExpect(status().isBadRequest());
        postAs(owner.token(), "/api/v1/swap-requests/" + swap.path("id").asLong() + "/approve", map("toDriverId", sita, "note", "ok"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("APPROVED"))
                .andExpect(jsonPath("$.data.toDriverId").value(sita));
        getAs(owner.token(), "/api/v1/dispatches/" + id).andExpect(jsonPath("$.data.driverId").value(sita))
                .andExpect(jsonPath("$.data.status").value("ASSIGNED"));
        getAs(driverLogin.token(), "/api/v1/driver/dispatches/" + id).andExpect(status().isNotFound());
    }

    @Test
    void driverDeclinesAndOwnerCancels() throws Exception {
        Instant start = day(6).plus(Duration.ofHours(10));
        long id = data(postAs(owner.token(), "/api/v1/dispatches", dispatchBody(ravi, bus2.getId(), start,
                start.plus(Duration.ofHours(1))))).path("id").asLong();
        postAs(driverLogin.token(), "/api/v1/driver/dispatches/" + id + "/decline", map("reason", "Vehicle not ready"))
                .andExpect(jsonPath("$.data.status").value("DECLINED"))
                .andExpect(jsonPath("$.data.declineReason").value("Vehicle not ready"));
        putAs(owner.token(), "/api/v1/dispatches/" + id, dispatchBody(ravi, bus1.getId(), start, start.plus(Duration.ofHours(1))))
                .andExpect(jsonPath("$.data.status").value("ASSIGNED")).andExpect(jsonPath("$.data.deviceId").value(bus1.getId()));
        postAs(owner.token(), "/api/v1/dispatches/" + id + "/cancel", map("reason", "Holiday"))
                .andExpect(jsonPath("$.data.status").value("CANCELLED"));
        getAs(owner.token(), "/api/v1/dispatches", "status", "CANCELLED", "from", day(0).toString(), "to", day(10).toString())
                .andExpect(jsonPath("$.total").value(1));
        postAs(driverLogin.token(), "/api/v1/dispatches", dispatchBody(ravi, bus1.getId(), start, start.plusSeconds(60)))
                .andExpect(status().isForbidden());
    }

    private static JsonNode check(JsonNode checks, String code) {
        for (JsonNode c : checks) {
            if (code.equals(c.path("code").asText())) {
                return c;
            }
        }
        throw new AssertionError("No check " + code);
    }

    private static List<String> codes(JsonNode conflicts) {
        List<String> out = new java.util.ArrayList<>();
        conflicts.forEach(c -> out.add(c.path("code").asText()));
        return out;
    }
}
