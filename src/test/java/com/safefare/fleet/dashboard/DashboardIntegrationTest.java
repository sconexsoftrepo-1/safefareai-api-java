package com.safefare.fleet.dashboard;

import com.fasterxml.jackson.databind.JsonNode;
import com.safefare.fleet.asset.Device;
import com.safefare.fleet.reference.AlarmType;
import com.safefare.fleet.support.OperationsTestBase;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class DashboardIntegrationTest extends OperationsTestBase {

    private static final int HARSH_BRAKE = 990501;

    private Session s;
    private Device driving;
    private Device parked;
    private long openTrip;

    @BeforeEach
    void fixtures() throws Exception {
        s = session("FLEET OWNER");
        driving = device(s, "Hyd Bus 1");
        parked = device(s, "Hyd Bus 2");
        Device offline = device(s, "Hyd Bus 3");
        device(s, "Hyd Bus 4"); // never reported
        Instant now = now();
        latest(s, driving.getId(), 1, 80, now);
        latest(s, parked.getId(), 2, 60, now);
        latest(s, offline.getId(), 0, 10, now.minus(Duration.ofDays(2)));

        Instant tripStart = now.minus(Duration.ofMinutes(20));
        openTrip = trip(s, driving.getId(), null, tripStart, null, 12);
        trip(s, parked.getId(), null, day(-1).plus(Duration.ofHours(10)), day(-1).plus(Duration.ofHours(11)), 30);
        position(s, driving.getId(), tripStart.plus(Duration.ofMinutes(1)), 17.40, 78.40);
        position(s, driving.getId(), tripStart.plus(Duration.ofMinutes(2)), 17.41, 78.41);
        alarmType(HARSH_BRAKE, "IT Harsh Braking", AlarmType.CATEGORY_GENERAL, (short) 2);
        alarm(s, driving.getId(), HARSH_BRAKE, tripStart.plus(Duration.ofMinutes(3)), 2);
    }

    @Test
    void dashboardCards() throws Exception {
        JsonNode o = data(getAs(s.token(), "/api/v1/dashboard/overview").andExpect(status().isOk()));
        assertThat(o.at("/vehicles/total").asInt()).isEqualTo(4);
        assertThat(o.at("/vehicles/online").asInt()).isEqualTo(2);
        assertThat(o.at("/vehicles/offline").asInt()).isEqualTo(1);
        assertThat(o.at("/vehicles/neverOnline").asInt()).isEqualTo(1);
        assertThat(o.at("/trips/tripsInProgress").asInt()).isEqualTo(1);
        assertThat(o.at("/safety/total").asInt()).isEqualTo(1);
        assertThat(o.at("/safety/open").asInt()).isEqualTo(1);
        assertThat(o.at("/health/staleOver24h").asInt()).isEqualTo(1);
        assertThat(o.at("/health/lowBattery").asInt()).isEqualTo(1);
        assertThat(o.at("/operations/unreadNotifications").asLong()).isZero();

        getAs(s.token(), "/api/v1/dashboard/fleet-status").andExpect(jsonPath("$.total").value(6))
                .andExpect(jsonPath("$.data[0].status").value("DRIVING")).andExpect(jsonPath("$.data[0].percent").value(25.0));
        getAs(s.token(), "/api/v1/dashboard/vehicles").andExpect(jsonPath("$.data.parked").value(1));
        getAs(s.token(), "/api/v1/dashboard/active-trips").andExpect(jsonPath("$.data.tripsInProgress").value(1));
        getAs(s.token(), "/api/v1/dashboard/safety-events").andExpect(jsonPath("$.data.bySeverity.2").value(1));
        getAs(s.token(), "/api/v1/dashboard/device-health").andExpect(jsonPath("$.data.online").value(2));
        JsonNode trends = data(getAs(s.token(), "/api/v1/dashboard/trends", "from", day(-2).toString()));
        assertThat(trends.size()).isEqualTo(3);
        int trips = 0;
        for (JsonNode d : trends) {
            trips += d.path("trips").asInt();
        }
        assertThat(trips).isEqualTo(2);

        getAs(s.token(), "/api/v1/devices/" + driving.getId() + "/summary").andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("DRIVING"))
                .andExpect(jsonPath("$.data.vehicle.name").value("Hyd Bus 1"))
                .andExpect(jsonPath("$.data.state.batteryPct").value(80))
                .andExpect(jsonPath("$.data.openAlerts").value(1))
                .andExpect(jsonPath("$.data.recentAlerts[0].alarmName").value("IT Harsh Braking"));
        getAs(s.token(), "/api/v1/devices/999999999/summary").andExpect(status().isNotFound());
    }

    @Test
    void tripsListRouteAndSummary() throws Exception {
        getAs(s.token(), "/api/v1/trips").andExpect(status().isOk()).andExpect(jsonPath("$.total").value(2))
                .andExpect(jsonPath("$.data[0].id").value(openTrip)).andExpect(jsonPath("$.data[0].inProgress").value(true));
        getAs(s.token(), "/api/v1/trips", "deviceId", String.valueOf(parked.getId())).andExpect(jsonPath("$.total").value(1))
                .andExpect(jsonPath("$.data[0].distanceKm").value(30.0));
        getAs(s.token(), "/api/v1/trips/" + openTrip + "/route").andExpect(status().isOk())
                .andExpect(jsonPath("$.data.points.length()").value(2))
                .andExpect(jsonPath("$.data.events[0].alarmTypeId").value(HARSH_BRAKE));
        getAs(s.token(), "/api/v1/trips/summary").andExpect(jsonPath("$.data.tripCount").value(2))
                .andExpect(jsonPath("$.data.inProgressCount").value(1))
                .andExpect(jsonPath("$.data.totalDistanceKm").value(42.0))
                .andExpect(jsonPath("$.data.avgDistanceKm").value(21.0));
        getAs(s.token(), "/api/v1/trips", "from", now().toString(), "to", day(-3).toString()).andExpect(status().isBadRequest());
    }

    @Test
    void searchNotificationsGeofenceEventsAndAssistant() throws Exception {
        getAs(s.token(), "/api/v1/search", "q", "hyd bus").andExpect(status().isOk())
                .andExpect(jsonPath("$.data.vehicles.length()").value(4)).andExpect(jsonPath("$.data.alerts").isArray());
        getAs(s.token(), "/api/v1/search", "q", "harsh").andExpect(jsonPath("$.data.alerts[0].type").value("ALERT"));
        getAs(s.token(), "/api/v1/search", "q", "100%").andExpect(jsonPath("$.total").value(0));
        getAs(s.token(), "/api/v1/search", "q", "h").andExpect(status().isBadRequest());

        for (int i = 0; i < 2; i++) {
            jdbc.update("INSERT INTO dbo.notifications (tenant_id, user_id, type, title, channel) VALUES (?, ?, 'SYSTEM', ?, 'INAPP')",
                    s.tenantId(), s.user().getId(), "Note " + i);
        }
        getAs(s.token(), "/api/v1/notifications/unread-count").andExpect(jsonPath("$.data.unread").value(2));
        long first = data(getAs(s.token(), "/api/v1/notifications")).get(0).path("id").asLong();
        postAs(s.token(), "/api/v1/notifications/" + first + "/read", null).andExpect(jsonPath("$.data.read").value(true));
        getAs(s.token(), "/api/v1/notifications", "unreadOnly", "true").andExpect(jsonPath("$.total").value(1));
        postAs(s.token(), "/api/v1/notifications/" + first + "/unread", null).andExpect(jsonPath("$.data.read").value(false));
        postAs(s.token(), "/api/v1/notifications/read-all", null).andExpect(jsonPath("$.data.updated").value(2));
        Session other = session("FLEET OWNER");
        postAs(other.token(), "/api/v1/notifications/" + first + "/read", null).andExpect(status().isNotFound());

        long fence = jdbc.queryForObject("INSERT INTO dbo.geofences (tenant_id, name, shape_type) OUTPUT inserted.id VALUES (?, 'Depot', 'AREA')",
                Long.class, s.tenantId());
        Instant t = now().minus(Duration.ofHours(1));
        jdbc.update("INSERT INTO dbo.geofence_events (tenant_id, geofence_id, device_id, event_type, event_time) VALUES (?, ?, ?, 'ENTER', ?)",
                s.tenantId(), fence, driving.getId(), ts(t));
        jdbc.update("INSERT INTO dbo.geofence_events (tenant_id, geofence_id, device_id, event_type, event_time) VALUES (?, ?, ?, 'EXIT', ?)",
                s.tenantId(), fence, driving.getId(), ts(t.plus(Duration.ofMinutes(20))));
        getAs(s.token(), "/api/v1/geofences/events").andExpect(status().isOk()).andExpect(jsonPath("$.total").value(2))
                .andExpect(jsonPath("$.data[0].eventType").value("EXIT")).andExpect(jsonPath("$.data[0].geofenceName").value("Depot"));
        getAs(s.token(), "/api/v1/geofences/events", "eventType", "ENTER").andExpect(jsonPath("$.total").value(1));
        getAs(s.token(), "/api/v1/geofences/events/summary").andExpect(jsonPath("$.data.byType.EXIT").value(1));
        getAs(s.token(), "/api/v1/geofences/events", "eventType", "NOPE").andExpect(status().isBadRequest());

        getAs(s.token(), "/api/v1/assistant/prompts").andExpect(jsonPath("$.total").value(8));
        postAs(s.token(), "/api/v1/assistant/ask", map("question", "How many vehicles are online right now?"))
                .andExpect(jsonPath("$.data.intent").value("FLEET_STATUS"))
                .andExpect(jsonPath("$.data.answer").value(containsString("2 of 4 vehicles are online")))
                .andExpect(jsonPath("$.data.simulated").value(true));
        postAs(s.token(), "/api/v1/assistant/ask", map("question", "Any open alerts today?"))
                .andExpect(jsonPath("$.data.intent").value("OPEN_ALERTS"))
                .andExpect(jsonPath("$.data.answer").value(containsString("1 safety events")));
        postAs(s.token(), "/api/v1/assistant/ask", map("question", "hello")).andExpect(jsonPath("$.data.intent").value("HELP"));
        postAs(s.token(), "/api/v1/assistant/ask", map("question", "")).andExpect(status().isBadRequest());
    }
}
