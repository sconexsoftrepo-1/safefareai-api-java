package com.safefare.fleet.driverapp;

import com.fasterxml.jackson.databind.JsonNode;
import com.safefare.fleet.asset.Device;
import com.safefare.fleet.reference.AlarmType;
import com.safefare.fleet.support.OperationsTestBase;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class DriverAlertPollIntegrationTest extends OperationsTestBase {

    private static final int AI_PHONE = 990951;
    private static final int ROUTINE_SPEED = 990952;

    private Session owner;
    private Session me;
    private Device bus;
    private Device otherBus;
    private long driverId;

    @BeforeEach
    void fixtures() throws Exception {
        owner = session("FLEET OWNER");
        me = driverUser(owner, "poll");
        bus = device(owner, "Poll Bus 1");
        otherBus = device(owner, "Poll Bus 2");
        driverId = driver(owner, "Poll Driver", me.user().getId(), LocalDate.now(ZoneOffset.UTC).plusYears(1));
        postAs(owner.token(), "/api/v1/drivers/" + driverId + "/assignments", map("deviceId", bus.getId()))
                .andExpect(status().isCreated());
        jdbc.update("UPDATE dbo.device_driver_assignments SET assigned_from = ? WHERE driver_id = ?",
                ts(now().minus(Duration.ofDays(2))), driverId);
        alarmType(AI_PHONE, "IT Poll Phone Call", (short) 4, (short) 3);
        alarmType(ROUTINE_SPEED, "IT Poll Overspeed", AlarmType.CATEGORY_GENERAL, (short) 2);
    }

    @Test
    void pollsTheDriversAlertsBySeverityWithCursor() throws Exception {
        Instant t = now().minus(Duration.ofHours(2));
        long critical = alarm(owner, bus.getId(), AI_PHONE, t, 1);
        alarm(owner, bus.getId(), AI_PHONE, t.plusSeconds(60), 3);
        long overspeed = alarm(owner, bus.getId(), ROUTINE_SPEED, t.plusSeconds(120), 2);
        alarm(owner, bus.getId(), ROUTINE_SPEED, t.plusSeconds(180), 4);
        alarm(owner, otherBus.getId(), AI_PHONE, t, 1);                         // another vehicle, no driver
        alarm(owner, bus.getId(), AI_PHONE, now().minus(Duration.ofHours(30)), 1); // older than 24 h

        JsonNode r = data(getAs(me.token(), "/api/v1/driver/notifications/poll").andExpect(status().isOk()));
        assertThat(r.at("/driverId").asLong()).isEqualTo(driverId);
        assertThat(r.at("/currentVehicle/deviceId").asLong()).isEqualTo(bus.getId());
        assertThat(r.at("/total").asInt()).isEqualTo(4);
        assertThat(r.at("/hasNew").asBoolean()).isTrue();
        assertThat(r.at("/severityCounts/0/severity").asText()).isEqualTo("CRITICAL");
        assertThat(r.at("/severityCounts/0/total").asInt()).isEqualTo(1);
        assertThat(r.at("/severityCounts/3/severity").asText()).isEqualTo("LOW");
        assertThat(r.at("/aiEvents/total").asInt()).isEqualTo(2);
        assertThat(r.at("/aiEvents/bySeverity/0/items/0/id").asLong()).isEqualTo(critical);
        assertThat(r.at("/aiEvents/bySeverity/0/items/0/category").asText()).isEqualTo("AI_EVENT");
        assertThat(r.at("/alarms/total").asInt()).isEqualTo(2);
        assertThat(r.at("/alarms/bySeverity/1/severity").asText()).isEqualTo("HIGH");
        assertThat(r.at("/alarms/bySeverity/1/items/0/id").asLong()).isEqualTo(overspeed);

        long lastId = r.at("/lastId").asLong();
        JsonNode none = data(getAs(me.token(), "/api/v1/driver/notifications/poll", "afterId", String.valueOf(lastId))
                .andExpect(status().isOk()));
        assertThat(none.at("/total").asInt()).isZero();
        assertThat(none.at("/hasNew").asBoolean()).isFalse();
        assertThat(none.at("/lastId").asLong()).isEqualTo(lastId);

        long fresh = alarm(owner, bus.getId(), ROUTINE_SPEED, now().minus(Duration.ofMinutes(1)), 1);
        JsonNode next = data(getAs(me.token(), "/api/v1/driver/notifications/poll", "afterId", String.valueOf(lastId))
                .andExpect(status().isOk()));
        assertThat(next.at("/total").asInt()).isEqualTo(1);
        assertThat(next.at("/alarms/bySeverity/0/items/0/id").asLong()).isEqualTo(fresh);
        assertThat(next.at("/lastId").asLong()).isEqualTo(fresh);

        getAs(owner.token(), "/api/v1/driver/notifications/poll").andExpect(status().isForbidden());
    }
}
