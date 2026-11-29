package com.safefare.fleet.report;

import com.fasterxml.jackson.databind.JsonNode;
import com.safefare.fleet.asset.Device;
import com.safefare.fleet.reference.AlarmType;
import com.safefare.fleet.support.OperationsTestBase;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class JourneyReportIntegrationTest extends OperationsTestBase {

    private static final int HARSH_BRAKE = 990601;
    private static final int COLLISION = 990602;

    private Session s;
    private Device bus;
    private long driverId;
    private long tripWithAlerts;
    private Instant t1;

    @BeforeEach
    void fixtures() throws Exception {
        s = session("FLEET OWNER");
        bus = device(s, "Journey Bus 1");
        Device other = device(s, "Journey Bus 2");
        latest(s, bus.getId(), 2, 75, now());
        driverId = driver(s, "Ravi Kumar", null, LocalDate.now().plusYears(2));
        postAs(s.token(), "/api/v1/drivers/" + driverId + "/assignments",
                map("deviceId", bus.getId(), "from", day(-5).toString())).andExpect(status().isCreated());

        alarmType(HARSH_BRAKE, "IT Harsh Braking", AlarmType.CATEGORY_GENERAL, (short) 2);
        alarmType(COLLISION, "IT Forward Collision", (short) 2, (short) 1);

        // trip 1 (driver attributed through the assignment): 2 alerts inside, odometer from positions
        t1 = day(-2).plus(Duration.ofHours(8));
        tripWithAlerts = trip(s, bus.getId(), null, t1, t1.plus(Duration.ofHours(1)), 40);
        jdbc.update("INSERT INTO dbo.device_positions (tenant_id, device_id, device_time, lat, lon, speed_kmh, mileage_km) "
                + "VALUES (?, ?, ?, 17.40, 78.40, 30, 1000.000), (?, ?, ?, 17.50, 78.50, 30, 1040.000)",
                s.tenantId(), bus.getId(), ts(t1.plus(Duration.ofMinutes(1))),
                s.tenantId(), bus.getId(), ts(t1.plus(Duration.ofMinutes(59))));
        alarm(s, bus.getId(), HARSH_BRAKE, t1.plus(Duration.ofMinutes(10)), 2);
        alarm(s, bus.getId(), COLLISION, t1.plus(Duration.ofMinutes(20)), 1);
        // trip 2, no alerts; one alert outside any trip
        Instant t2 = day(-1).plus(Duration.ofHours(9));
        trip(s, bus.getId(), driverId, t2, t2.plus(Duration.ofMinutes(30)), 10);
        alarm(s, bus.getId(), HARSH_BRAKE, day(-1).plus(Duration.ofHours(20)), 2);
        // another vehicle's trip and alert stay out of the report
        trip(s, other.getId(), null, t1, t1.plus(Duration.ofHours(1)), 99);
        alarm(s, other.getId(), COLLISION, t1.plus(Duration.ofMinutes(5)), 1);

        // a dispatch matching trip 1 gives the origin / destination names
        jdbc.update("""
                INSERT INTO dbo.dispatches (tenant_id, device_id, driver_id, title, origin, destination, scheduled_start,
                                            scheduled_end, status)
                VALUES (?, ?, ?, 'Airport run', 'Depot', 'Airport', ?, ?, 'COMPLETED')
                """, s.tenantId(), bus.getId(), driverId, ts(t1), ts(t1.plus(Duration.ofHours(1))));
    }

    @Test
    void deviceJourneyCombinesTripsAlertsDriversAndMileage() throws Exception {
        JsonNode r = data(getAs(s.token(), "/api/v1/reports/journey", "deviceId", bus.getId().toString(),
                "from", day(-3).toString(), "to", now().toString()).andExpect(status().isOk()));

        assertThat(r.at("/summary/tripCount").asInt()).isEqualTo(2);
        assertThat(r.at("/summary/totalDistanceKm").decimalValue()).isEqualByComparingTo("50");
        assertThat(r.at("/summary/alertCount").asInt()).isEqualTo(3);
        assertThat(r.at("/summary/alertsDuringTrips").asInt()).isEqualTo(2);
        assertThat(r.at("/summary/severeAlerts").asInt()).isEqualTo(1);

        assertThat(r.at("/vehicles/0/deviceName").asText()).isEqualTo("Journey Bus 1");
        assertThat(r.at("/vehicles/0/live/status").asText()).isEqualTo("PARKED");

        JsonNode trip = r.at("/trips/0");
        assertThat(trip.path("tripId").asLong()).isEqualTo(tripWithAlerts);
        assertThat(trip.path("driverId").asLong()).isEqualTo(driverId);
        assertThat(trip.at("/from/label").asText()).isEqualTo("Depot");
        assertThat(trip.at("/to/label").asText()).isEqualTo("Airport");
        assertThat(trip.path("alertCount").asInt()).isEqualTo(2);
        assertThat(trip.path("penaltyPoints").asInt()).isEqualTo(15);
        assertThat(trip.path("odometerStartKm").decimalValue()).isEqualByComparingTo("1000");
        assertThat(trip.path("odometerEndKm").decimalValue()).isEqualByComparingTo("1040");
        assertThat(trip.at("/dispatch/title").asText()).isEqualTo("Airport run");
        assertThat(r.at("/trips/1/alertCount").asInt()).isZero();

        JsonNode driver = r.at("/drivers/0");
        assertThat(r.path("drivers").size()).isEqualTo(1);
        assertThat(driver.path("name").asText()).isEqualTo("Ravi Kumar");
        assertThat(driver.at("/profile/licence/number").asText()).isEqualTo("DL-Ravi-Kumar");
        assertThat(driver.at("/performance/tripCount").asInt()).isEqualTo(2);
        assertThat(driver.at("/performance/alertCount").asInt()).isEqualTo(3);
        assertThat(driver.at("/performance/penaltyPoints").asInt()).isEqualTo(20);
        assertThat(driver.at("/performance/safetyScore").asDouble()).isEqualTo(80.0);
        assertThat(driver.at("/performance/grade").asText()).isEqualTo("B");

        assertThat(r.at("/mileage/vehicles/0/odometerDistanceKm").decimalValue()).isEqualByComparingTo("40");
        assertThat(r.at("/mileage/daily").size()).isGreaterThanOrEqualTo(3);
        assertThat(r.at("/alerts/total").asInt()).isEqualTo(3);
        assertThat(r.at("/alerts/outsideTrips").asInt()).isEqualTo(1);
        assertThat(r.at("/alerts/items").size()).isEqualTo(3);
        assertThat(r.at("/dispatches/total").asInt()).isEqualTo(1);
        assertThat(r.at("/dispatches/completed").asInt()).isEqualTo(1);
    }

    @Test
    void driverJourneyAndValidation() throws Exception {
        JsonNode r = data(getAs(s.token(), "/api/v1/reports/journey", "driverId", String.valueOf(driverId),
                "from", day(-3).toString(), "includeAlertItems", "false").andExpect(status().isOk()));
        assertThat(r.at("/summary/tripCount").asInt()).isEqualTo(2);
        assertThat(r.path("vehicles").size()).isEqualTo(1);
        assertThat(r.at("/alerts/items").size()).isZero();
        assertThat(r.at("/trips/0/alerts").size()).isEqualTo(2);

        getAs(s.token(), "/api/v1/reports/journey").andExpect(status().isBadRequest());
        getAs(s.token(), "/api/v1/reports/journey", "deviceId", bus.getId().toString(),
                "from", day(-40).toString()).andExpect(status().isBadRequest());
        getAs(s.token(), "/api/v1/reports/journey", "deviceId", "999999999").andExpect(status().isNotFound());

        Session other = session("FLEET OWNER");
        getAs(other.token(), "/api/v1/reports/journey", "deviceId", bus.getId().toString())
                .andExpect(status().isNotFound());
        Session noReports = sessionWith("OPERATOR", "device.read");
        getAs(noReports.token(), "/api/v1/reports/journey", "deviceId", bus.getId().toString())
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value(403));
    }
}
