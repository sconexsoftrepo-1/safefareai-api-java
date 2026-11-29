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
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class TripReportIntegrationTest extends OperationsTestBase {

    private static final int HARSH_BRAKE = 990701;
    private static final int COLLISION = 990702;

    private Session s;
    private Device bus;
    private Device other;
    private long driverId;
    private long otherDriverId;
    private long tripWithAlerts;
    private long cleanTrip;
    private Instant t1;

    @BeforeEach
    void fixtures() throws Exception {
        s = session("FLEET OWNER");
        bus = device(s, "Trip Report Bus 1");
        other = device(s, "Trip Report Bus 2");
        latest(s, bus.getId(), 2, 75, now());
        driverId = driver(s, "Trip Driver One", null, LocalDate.now().plusYears(2));
        otherDriverId = driver(s, "Trip Driver Two", null, LocalDate.now().plusYears(2));
        postAs(s.token(), "/api/v1/drivers/" + driverId + "/assignments",
                map("deviceId", bus.getId(), "from", day(-5).toString())).andExpect(status().isCreated());

        alarmType(HARSH_BRAKE, "IT Trip Harsh Braking", AlarmType.CATEGORY_GENERAL, (short) 2);
        alarmType(COLLISION, "IT Trip Forward Collision", (short) 2, (short) 1);

        // trip 1: driver through the assignment, 1 routine alarm + 1 AI alert, positions with an overspeed
        t1 = day(-2).plus(Duration.ofHours(8));
        tripWithAlerts = trip(s, bus.getId(), null, t1, t1.plus(Duration.ofHours(1)), 40);
        positions(t1, new double[][]{{17.40, 78.40, 30, 1000}, {17.41, 78.41, 95, 1005}, {17.42, 78.42, 100, 1010},
                {17.43, 78.43, 40, 1020}, {17.50, 78.50, 0, 1040}});
        jdbc.update("INSERT INTO dbo.trip_stops (trip_id, tenant_id, stop_type, start_time, end_time, lat, lon) "
                        + "VALUES (?, ?, 'IDLING', ?, ?, 17.43, 78.43)", tripWithAlerts, s.tenantId(),
                ts(t1.plus(Duration.ofMinutes(30))), ts(t1.plus(Duration.ofMinutes(35))));
        long collision = alarm(s, bus.getId(), COLLISION, t1.plus(Duration.ofMinutes(20)), 1);
        alarmMedia(s, collision, t1.plus(Duration.ofMinutes(20)), "IMAGE", "https://example.test/c.jpg");
        alarm(s, bus.getId(), HARSH_BRAKE, t1.plus(Duration.ofMinutes(10)), 2);
        jdbc.update("""
                INSERT INTO dbo.dispatches (tenant_id, device_id, driver_id, title, origin, destination, scheduled_start,
                                            scheduled_end, status)
                VALUES (?, ?, ?, 'Airport run', 'Depot', 'Airport', ?, ?, 'COMPLETED')
                """, s.tenantId(), bus.getId(), driverId, ts(t1), ts(t1.plus(Duration.ofHours(1))));

        // trip 2: same bus, explicit other driver, no alerts; an alarm after the trip stays out of it
        Instant t2 = day(-1).plus(Duration.ofHours(9));
        cleanTrip = trip(s, bus.getId(), otherDriverId, t2, t2.plus(Duration.ofMinutes(30)), 10);
        alarm(s, bus.getId(), HARSH_BRAKE, t2.plus(Duration.ofHours(2)), 2);
        // another vehicle's trip
        trip(s, other.getId(), null, t1, t1.plus(Duration.ofHours(1)), 99);
    }

    @Test
    void listFiltersByDriverAndShowsPerTripCounts() throws Exception {
        JsonNode r = data(getAs(s.token(), "/api/v1/reports/trips", "driverId", String.valueOf(driverId),
                "from", day(-3).toString(), "to", now().toString()).andExpect(status().isOk()));

        assertThat(r.at("/total").asInt()).isEqualTo(1);
        JsonNode row = r.at("/trips/0");
        assertThat(row.at("/tripId").asLong()).isEqualTo(tripWithAlerts);
        assertThat(row.at("/driverName").asText()).isEqualTo("Trip Driver One");
        assertThat(row.at("/driverAttribution").asText()).isEqualTo("ASSIGNMENT");
        assertThat(row.at("/alertCount").asInt()).isEqualTo(1);
        assertThat(row.at("/alarmCount").asInt()).isEqualTo(1);
        assertThat(row.at("/severeCount").asInt()).isEqualTo(1);
        assertThat(row.at("/penaltyPoints").asInt()).isEqualTo(15);
        assertThat(row.at("/odometerDistanceKm").decimalValue()).isEqualByComparingTo("40");
        assertThat(row.at("/from/label").asText()).isEqualTo("Depot");
        assertThat(row.at("/dispatchTitle").asText()).isEqualTo("Airport run");
        assertThat(r.at("/totals/totalDistanceKm").decimalValue()).isEqualByComparingTo("40");
    }

    @Test
    void listFiltersByAlertsDeviceAndSorts() throws Exception {
        JsonNode noAlerts = data(getAs(s.token(), "/api/v1/reports/trips", "deviceIds", bus.getId().toString(),
                "hasAlerts", "false", "from", day(-3).toString(), "to", now().toString()).andExpect(status().isOk()));
        assertThat(noAlerts.at("/total").asInt()).isEqualTo(1);
        assertThat(noAlerts.at("/trips/0/tripId").asLong()).isEqualTo(cleanTrip);

        JsonNode severe = data(getAs(s.token(), "/api/v1/reports/trips", "maxSeverity", "1",
                "from", day(-3).toString(), "to", now().toString()).andExpect(status().isOk()));
        assertThat(severe.at("/trips").findValuesAsText("tripId")).containsExactly(String.valueOf(tripWithAlerts));

        JsonNode sorted = data(getAs(s.token(), "/api/v1/reports/trips", "sort", "distanceKm,asc",
                "deviceIds", bus.getId() + "," + other.getId(),
                "from", day(-3).toString(), "to", now().toString()).andExpect(status().isOk()));
        assertThat(sorted.at("/totals/tripCount").asInt()).isEqualTo(3);
        assertThat(sorted.at("/totals/vehicleCount").asInt()).isEqualTo(2);
        assertThat(sorted.at("/trips/0/distanceKm").decimalValue()).isEqualByComparingTo("10");

        getAs(s.token(), "/api/v1/reports/trips", "sort", "bogus").andExpect(status().isBadRequest());
        getAs(s.token(), "/api/v1/reports/trips", "status", "SOMETIMES").andExpect(status().isBadRequest());
    }

    @Test
    void detailCombinesEverythingAboutOneTrip() throws Exception {
        JsonNode r = data(getAs(s.token(), "/api/v1/reports/trips/" + tripWithAlerts, "speedLimitKmh", "80")
                .andExpect(status().isOk()));

        assertThat(r.at("/trip/status").asText()).isEqualTo("COMPLETED");
        assertThat(r.at("/trip/idlingCount").asInt()).isEqualTo(1);
        assertThat(r.at("/trip/idlingStopSeconds").asLong()).isEqualTo(300);
        assertThat(r.at("/vehicle/deviceName").asText()).isEqualTo("Trip Report Bus 1");
        assertThat(r.at("/driver/driverId").asLong()).isEqualTo(driverId);
        assertThat(r.at("/driver/profile/name").asText()).isEqualTo("Trip Driver One");
        assertThat(r.at("/dispatch/origin").asText()).isEqualTo("Depot");

        assertThat(r.at("/locations/pointCount").asInt()).isEqualTo(5);
        assertThat(r.at("/locations/route").size()).isEqualTo(5);
        assertThat(r.at("/mileage/odometerStartKm").decimalValue()).isEqualByComparingTo("1000");
        assertThat(r.at("/mileage/odometerDistanceKm").decimalValue()).isEqualByComparingTo("40");
        assertThat(r.at("/mileage/gpsDistanceKm").decimalValue()).isPositive();

        assertThat(r.at("/speed/overspeedCount").asInt()).isEqualTo(1);
        assertThat(r.at("/speed/overspeeds/0/maxSpeedKmh").asDouble()).isEqualTo(100.0);

        assertThat(r.at("/alerts/total").asInt()).isEqualTo(1);
        assertThat(r.at("/alerts/items/0/alert/alarmName").asText()).isEqualTo("IT Trip Forward Collision");
        assertThat(r.at("/alerts/items/0/evidence/0/mediaType").asText()).isEqualTo("IMAGE");
        assertThat(r.at("/alarms/total").asInt()).isEqualTo(1);
        assertThat(r.at("/safety/penaltyPoints").asInt()).isEqualTo(15);

        JsonNode timeline = r.at("/timeline");
        assertThat(timeline.get(0).at("/type").asText()).isEqualTo("TRIP_START");
        assertThat(timeline.get(timeline.size() - 1).at("/type").asText()).isEqualTo("TRIP_END");
        assertThat(timeline.findValuesAsText("type")).contains("ALERT", "ALARM", "OVERSPEED", "STOP_START", "STOP_END");
    }

    @Test
    void detailOfAnotherTenantsOrUnknownTripIs404() throws Exception {
        getAs(s.token(), "/api/v1/reports/trips/999999999").andExpect(status().isNotFound());
        Session stranger = session("FLEET OWNER");
        getAs(stranger.token(), "/api/v1/reports/trips/" + tripWithAlerts).andExpect(status().isNotFound());
    }

    /** {lat, lon, speed, odometer} at one-minute steps from {@code start} + 1 minute. */
    private void positions(Instant start, double[][] points) {
        for (int i = 0; i < points.length; i++) {
            double[] p = points[i];
            jdbc.update("INSERT INTO dbo.device_positions (tenant_id, device_id, device_time, lat, lon, speed_kmh, "
                            + "mileage_km) VALUES (?, ?, ?, ?, ?, ?, ?)", s.tenantId(), bus.getId(),
                    ts(start.plus(Duration.ofMinutes(i + 1))), p[0], p[1], p[2], p[3]);
        }
    }
}
