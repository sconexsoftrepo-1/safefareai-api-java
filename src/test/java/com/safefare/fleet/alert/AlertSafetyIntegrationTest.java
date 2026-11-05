package com.safefare.fleet.alert;

import com.fasterxml.jackson.databind.JsonNode;
import com.safefare.fleet.asset.Device;
import com.safefare.fleet.reference.AlarmType;
import com.safefare.fleet.safety.SafetyService;
import com.safefare.fleet.support.OperationsTestBase;
import com.safefare.fleet.user.User;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class AlertSafetyIntegrationTest extends OperationsTestBase {

    private static final int FATIGUE = 990401;
    private static final int OVERSPEED = 990402;

    private Session s;
    private Device bus;
    private long driverId;
    private long fatigueAlarm;
    private Instant fatigueTime;

    @BeforeEach
    void fixtures() throws Exception {
        s = session("FLEET OWNER");
        bus = device(s, "TS10 CD 2001");
        alarmType(FATIGUE, "IT Driver Fatigue", (short) 4, (short) 1);
        alarmType(OVERSPEED, "IT Overspeed", AlarmType.CATEGORY_GENERAL, (short) 3);
        driverId = driver(s, "Anil Verma", null, null);
        postAs(s.token(), "/api/v1/drivers/" + driverId + "/assignments",
                map("deviceId", bus.getId(), "from", now().minus(Duration.ofDays(2)).toString())).andExpect(status().isCreated());
        fatigueTime = now().minus(Duration.ofHours(2));
        fatigueAlarm = alarm(s, bus.getId(), FATIGUE, fatigueTime, 1);
        alarmMedia(s, fatigueAlarm, fatigueTime, "VIDEO", "http://vendor.test/fatigue.mp4");
        alarmMedia(s, fatigueAlarm, fatigueTime, "IMAGE", "http://vendor.test/fatigue.jpg");
        alarm(s, bus.getId(), OVERSPEED, now().minus(Duration.ofHours(1)), 3);
        trip(s, bus.getId(), driverId, now().minus(Duration.ofHours(3)), now().minus(Duration.ofHours(2)), 50);
    }

    @Test
    void searchFiltersAndAttributesTheAssignedDriver() throws Exception {
        getAs(s.token(), "/api/v1/alerts").andExpect(status().isOk()).andExpect(jsonPath("$.total").value(2))
                .andExpect(jsonPath("$.data[0].alarmTypeId").value(OVERSPEED))
                .andExpect(jsonPath("$.data[1].driverId").value(driverId))
                .andExpect(jsonPath("$.data[1].driverName").value("Anil Verma"));
        getAs(s.token(), "/api/v1/alerts", "kind", "AI").andExpect(jsonPath("$.total").value(1))
                .andExpect(jsonPath("$.data[0].kind").value("AI"));
        getAs(s.token(), "/api/v1/alerts", "severity", "1").andExpect(jsonPath("$.total").value(1));
        getAs(s.token(), "/api/v1/alerts", "keyword", "fatigue").andExpect(jsonPath("$.total").value(1));
        getAs(s.token(), "/api/v1/alerts", "driverId", String.valueOf(driverId)).andExpect(jsonPath("$.total").value(2));
        getAs(s.token(), "/api/v1/alerts", "status", "BOGUS").andExpect(status().isBadRequest());
        getAs(s.token(), "/api/v1/alerts/" + fatigueAlarm + "/evidence").andExpect(jsonPath("$.total").value(2));
        getAs(s.token(), "/api/v1/devices/" + bus.getId() + "/event-markers").andExpect(jsonPath("$.total").value(2))
                .andExpect(jsonPath("$.data[0].id").value(fatigueAlarm));
    }

    @Test
    void handlingWorkflowAcknowledgeAssignResolveReopen() throws Exception {
        User operator = user(s.tenant(), "OPERATOR", "op@" + s.tenant().getCode().toLowerCase() + ".test");
        entityManager.flush();
        String url = "/api/v1/alerts/" + fatigueAlarm;
        postAs(s.token(), url + "/resolve", map("outcome", "NOT_AN_OUTCOME")).andExpect(status().isBadRequest());
        postAs(s.token(), url + "/acknowledge", map("note", "Seen")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.alert.handlingStatus").value("ACKNOWLEDGED"));
        postAs(s.token(), url + "/acknowledge", null).andExpect(status().isConflict());
        postAs(s.token(), url + "/assign", map("assigneeUserId", operator.getId(), "note", "Call the driver"))
                .andExpect(jsonPath("$.data.alert.handlingStatus").value("IN_PROGRESS"))
                .andExpect(jsonPath("$.data.alert.assigneeUserId").value(operator.getId()));
        assertThat(count("SELECT COUNT(*) FROM dbo.notifications WHERE user_id = ? AND type = 'ALARM'", operator.getId())).isEqualTo(1);
        getAs(s.token(), "/api/v1/alerts", "assigneeUserId", String.valueOf(operator.getId())).andExpect(jsonPath("$.total").value(1));
        postAs(s.token(), url + "/comments", map("note", "Driver confirmed")).andExpect(status().isOk());
        postAs(s.token(), url + "/resolve", map("outcome", "CONFIRMED_ALARM", "note", "Rest break enforced"))
                .andExpect(jsonPath("$.data.alert.handlingStatus").value("RESOLVED"))
                .andExpect(jsonPath("$.data.alert.handlingOutcome").value("CONFIRMED_ALARM"))
                .andExpect(jsonPath("$.data.alert.handledBy").value(s.user().getId()));
        getAs(s.token(), "/api/v1/alerts", "openOnly", "true").andExpect(jsonPath("$.total").value(1));
        postAs(s.token(), url + "/reopen", null).andExpect(jsonPath("$.data.alert.handlingStatus").value("ACKNOWLEDGED"))
                .andExpect(jsonPath("$.data.alert.handlingOutcome").doesNotExist());
        postAs(s.token(), url + "/dismiss", map("note", "Test event"))
                .andExpect(jsonPath("$.data.alert.handlingStatus").value("DISMISSED"));
        JsonNode actions = data(getAs(s.token(), url + "/actions"));
        assertThat(actions.size()).isEqualTo(6);
        assertThat(actions.get(0).path("actionType").asText()).isEqualTo("ACKNOWLEDGE");

        Session viewer = session("DRIVER");
        postAs(viewer.token(), url + "/acknowledge", null).andExpect(status().isForbidden());
    }

    @Test
    void analyticsAndScores() throws Exception {
        JsonNode a = data(getAs(s.token(), "/api/v1/safety/analytics").andExpect(status().isOk()));
        assertThat(a.at("/totals/total").asInt()).isEqualTo(2);
        assertThat(a.at("/totals/severe").asInt()).isEqualTo(1);
        assertThat(a.at("/totals/ai").asInt()).isEqualTo(1);
        assertThat(a.at("/topDrivers/0/id").asLong()).isEqualTo(driverId);
        assertThat(a.at("/topDrivers/0/penaltyPoints").asInt()).isEqualTo(12);
        assertThat(a.at("/topVehicles/0/id").asLong()).isEqualTo(bus.getId());

        // 12 penalty points over 50 km (floored to 100 km): 100 - 12 = 88.0, grade B
        getAs(s.token(), "/api/v1/drivers/" + driverId + "/safety-score").andExpect(status().isOk())
                .andExpect(jsonPath("$.data.score.score").value(88.0)).andExpect(jsonPath("$.data.score.grade").value("B"))
                .andExpect(jsonPath("$.data.score.tripCount").value(1));
        getAs(s.token(), "/api/v1/safety/scores/vehicles").andExpect(jsonPath("$.data[0].id").value(bus.getId()))
                .andExpect(jsonPath("$.data[0].score").value(88.0));
        getAs(s.token(), "/api/v1/safety/scores/drivers").andExpect(jsonPath("$.data[0].id").value(driverId));
        getAs(s.token(), "/api/v1/drivers/" + driverId + "/safety-events").andExpect(jsonPath("$.total").value(2));

        assertThat(SafetyService.score(12, new BigDecimal("400"))).isEqualByComparingTo("97.0");
        assertThat(SafetyService.score(500, null)).isEqualByComparingTo("0.0");
        assertThat(SafetyService.grade(new BigDecimal("59.9"))).isEqualTo("D");
    }
}
