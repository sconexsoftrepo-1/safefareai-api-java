package com.safefare.fleet.dispatch;

import com.fasterxml.jackson.databind.JsonNode;
import com.safefare.fleet.asset.Device;
import com.safefare.fleet.support.OperationsTestBase;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Master trip = the dispatch: GPS auto start / completion from stored positions, separate driver / system timestamps,
 * GPS trip linking (dbo.trips.dispatch_id) and the master trip report. The GPS job is called directly
 * ({@link DispatchGpsService#evaluate}) inside the rolled-back test transaction.
 */
class DispatchMasterTripIntegrationTest extends OperationsTestBase {

    private static final double LAT = 17.40;
    private static final double O_LON = 78.40;
    private static final double D_LON = 78.43; // about 3.19 km east of the origin
    private static final double KM_PER_LON_DEG = 111.32 * Math.cos(Math.toRadians(LAT));

    @Autowired
    DispatchGpsService gps;

    private Session owner;
    private Session driverLogin;
    private Device bus;
    private long driverId;
    private Instant now;
    private Instant t;

    @BeforeEach
    void fixtures() throws Exception {
        owner = session("FLEET OWNER");
        driverLogin = driverUser(owner, "gpsdriver");
        bus = device(owner, "GPS Bus 1");
        driverId = driver(owner, "Gps Driver", driverLogin.user().getId(), LocalDate.now(ZoneOffset.UTC).plusYears(1));
        now = now();
        t = now.minus(Duration.ofMinutes(40)); // track start: parked at the origin
    }

    // ---- track: parked 10 min at the origin, drive east at 36 km/h (150 m per 15 s), stand at the destination --

    private void parked() {
        for (int s = 0; s <= 600; s += 15) {
            pos(t.plusSeconds(s), O_LON, 0);
        }
    }

    /** Drive points k (time t + 600 + 15k, 150k m east of the origin). */
    private void drive(int fromK, int toK) {
        for (int k = fromK; k <= toK; k++) {
            pos(t.plusSeconds(600 + 15L * k), O_LON + 0.150 * k / KM_PER_LON_DEG, 36);
        }
    }

    private void standAtDestination() {
        for (int s = 930; s <= 1530; s += 15) {
            pos(t.plusSeconds(s), D_LON, 0);
        }
    }

    private void pos(Instant time, double lon, float speed) {
        jdbc.update("INSERT INTO dbo.device_positions (tenant_id, device_id, device_time, lat, lon, speed_kmh) VALUES (?, ?, ?, ?, ?, ?)",
                owner.tenantId(), bus.getId(), ts(time), LAT, lon, speed);
    }

    private long dispatch(boolean withPoints, Instant start, Instant end) throws Exception {
        Object body = withPoints
                ? map("driverId", driverId, "deviceId", bus.getId(), "title", "Depot to Campus", "origin", "Depot",
                "destination", "Campus", "scheduledStart", start.toString(), "scheduledEnd", end.toString(),
                "originLat", LAT, "originLon", O_LON, "destinationLat", LAT, "destinationLon", D_LON)
                : map("driverId", driverId, "deviceId", bus.getId(), "title", "No coordinates", "origin", "Depot",
                "destination", "Campus", "scheduledStart", start.toString(), "scheduledEnd", end.toString());
        return data(postAs(owner.token(), "/api/v1/dispatches", body).andExpect(status().isCreated())).path("id").asLong();
    }

    private JsonNode get(long id) throws Exception {
        return data(getAs(owner.token(), "/api/v1/dispatches/" + id).andExpect(status().isOk()));
    }

    private int evaluate(long id) {
        return gps.evaluate(owner.tenantId(), id, now);
    }

    private Long linkedDispatch(long tripId) {
        return jdbc.queryForObject("SELECT dispatch_id FROM dbo.trips WHERE id = ?", Long.class, tripId);
    }

    // -------------------------------------------------------------------------------------------------

    @Test
    void gpsStartsAndCompletesThenDriverTimesAreKeptSeparately() throws Exception {
        long id = dispatch(true, now.minus(Duration.ofMinutes(20)), now.plus(Duration.ofHours(2)));
        JsonNode d = get(id);
        assertThat(d.path("status").asText()).isEqualTo("ASSIGNED");
        assertThat(d.path("gpsStatus").asText()).isEqualTo("PENDING");
        assertThat(d.path("originLat").asDouble()).isEqualTo(LAT);
        long gpsTrip = trip(owner, bus.getId(), null, t.plusSeconds(615), t.plusSeconds(915), 3.0);
        long unrelated = trip(owner, bus.getId(), null, t.minus(Duration.ofHours(5)), t.minus(Duration.ofHours(4)), 9.0);

        // parked at the origin: not started
        parked();
        assertThat(evaluate(id)).isZero();
        d = get(id);
        assertThat(d.path("status").asText()).isEqualTo("ASSIGNED");
        assertThat(d.path("gpsStatus").asText()).isEqualTo("AT_ORIGIN");

        // departs (the driver never accepted or pressed Start): GPS starts it
        drive(1, 15);
        assertThat(evaluate(id)).isPositive();
        d = get(id);
        Instant departure = t.plusSeconds(630); // first point beyond 150 + 50 m
        assertThat(d.path("status").asText()).isEqualTo("IN_PROGRESS");
        assertThat(d.path("startMethod").asText()).isEqualTo("GPS_AUTO");
        assertThat(Instant.parse(d.path("systemStartedAt").asText())).isEqualTo(departure);
        assertThat(Instant.parse(d.path("startedAt").asText())).isEqualTo(departure);
        assertThat(d.path("driverStartedAt").isNull()).isTrue();
        assertThat(d.path("gpsStatus").asText()).isEqualTo("DEPARTED");
        assertThat(linkedDispatch(gpsTrip)).isEqualTo(id);
        assertThat(linkedDispatch(unrelated)).isNull();

        // arrives and stays 10 minutes: GPS completes it
        drive(16, 21);
        standAtDestination();
        assertThat(evaluate(id)).isPositive();
        d = get(id);
        Instant arrival = t.plusSeconds(915); // first point within 150 m of the destination
        assertThat(d.path("status").asText()).isEqualTo("COMPLETED");
        assertThat(d.path("completionMethod").asText()).isEqualTo("GPS_AUTO");
        assertThat(Instant.parse(d.path("systemCompletedAt").asText())).isEqualTo(arrival);
        assertThat(Instant.parse(d.path("completedAt").asText())).isEqualTo(arrival);
        assertThat(d.path("gpsStatus").asText()).isEqualTo("ARRIVED");

        // repeated runs change nothing
        assertThat(evaluate(id)).isZero();

        // the driver presses Start and Complete afterwards: recorded separately, GPS times kept
        postAs(driverLogin.token(), "/api/v1/driver/dispatches/" + id + "/start", null).andExpect(status().isOk());
        postAs(driverLogin.token(), "/api/v1/driver/dispatches/" + id + "/complete", null).andExpect(status().isOk());
        postAs(driverLogin.token(), "/api/v1/driver/dispatches/" + id + "/start", null).andExpect(status().isOk());
        d = get(id);
        assertThat(d.path("driverStartedAt").isNull()).isFalse();
        assertThat(d.path("driverCompletedAt").isNull()).isFalse();
        assertThat(Instant.parse(d.path("systemStartedAt").asText())).isEqualTo(departure);
        assertThat(Instant.parse(d.path("systemCompletedAt").asText())).isEqualTo(arrival);
        assertThat(d.path("startMethod").asText()).isEqualTo("GPS_AUTO");
        assertThat(d.path("completionMethod").asText()).isEqualTo("GPS_AUTO");
        assertThat(d.path("status").asText()).isEqualTo("COMPLETED");

        // master trip report over the GPS window
        JsonNode r = data(getAs(owner.token(), "/api/v1/reports/master-trips/" + id).andExpect(status().isOk()));
        assertThat(r.at("/masterTrip/masterTripId").asLong()).isEqualTo(id);
        assertThat(r.at("/masterTrip/gpsAutomation").asBoolean()).isTrue();
        assertThat(r.at("/masterTrip/origin/radiusM").asInt()).isEqualTo(150);
        assertThat(r.at("/times/windowStartSource").asText()).isEqualTo("GPS");
        assertThat(r.at("/times/windowEndSource").asText()).isEqualTo("GPS");
        assertThat(Instant.parse(r.at("/times/windowStart").asText())).isEqualTo(departure);
        assertThat(r.at("/times/driverStartedAt").isNull()).isFalse();
        assertThat(r.at("/totals/distanceKm").asDouble()).isCloseTo(2.85, within(0.05)); // 300 m .. 3150 m
        assertThat(r.at("/totals/gpsTripCount").asInt()).isEqualTo(1);
        assertThat(r.at("/gpsTrips/0/tripId").asLong()).isEqualTo(gpsTrip);
        assertThat(r.at("/gpsTrips/0/linkedDispatchId").asLong()).isEqualTo(id);
        List<String> types = new ArrayList<>();
        r.at("/timeline").forEach(e -> types.add(e.path("type").asText()));
        assertThat(types).contains("SCHEDULED_START", "GPS_DEPARTURE", "GPS_TRIP_START", "GPS_ARRIVAL",
                "DRIVER_START", "DRIVER_COMPLETE").doesNotContain("TRIP_START", "TRIP_END");

        // the existing trip report of the GPS trip still works as before
        getAs(owner.token(), "/api/v1/reports/trips/" + gpsTrip).andExpect(status().isOk());
        JsonNode list = body(getAs(owner.token(), "/api/v1/reports/master-trips", "startMethod", "GPS_AUTO",
                "deviceId", bus.getId().toString()).andExpect(status().isOk()));
        assertThat(list.at("/total").asInt()).isEqualTo(1);
        assertThat(list.at("/data/0/gpsTripCount").asInt()).isEqualTo(1);
    }

    @Test
    void manualStartAndCompletionFirstThenGpsTimesAreAdded() throws Exception {
        long id = dispatch(true, now.minus(Duration.ofMinutes(20)), now.plus(Duration.ofHours(2)));
        postAs(driverLogin.token(), "/api/v1/driver/dispatches/" + id + "/accept", null).andExpect(status().isOk());
        postAs(driverLogin.token(), "/api/v1/driver/dispatches/" + id + "/start", null).andExpect(status().isOk());
        postAs(driverLogin.token(), "/api/v1/driver/dispatches/" + id + "/complete", null).andExpect(status().isOk());
        JsonNode d = get(id);
        assertThat(d.path("startMethod").asText()).isEqualTo("MANUAL");
        assertThat(d.path("completionMethod").asText()).isEqualTo("MANUAL");
        assertThat(d.path("driverStartedAt").asText()).isEqualTo(d.path("startedAt").asText());
        assertThat(d.path("systemStartedAt").isNull()).isTrue();

        // the GPS data arrives late
        parked();
        drive(1, 21);
        standAtDestination();
        assertThat(evaluate(id)).isEqualTo(2);
        d = get(id);
        assertThat(Instant.parse(d.path("systemStartedAt").asText())).isEqualTo(t.plusSeconds(630));
        assertThat(Instant.parse(d.path("systemCompletedAt").asText())).isEqualTo(t.plusSeconds(915));
        assertThat(d.path("startMethod").asText()).isEqualTo("MANUAL");
        assertThat(d.path("completionMethod").asText()).isEqualTo("MANUAL");
        assertThat(d.path("status").asText()).isEqualTo("COMPLETED");
        assertThat(evaluate(id)).isZero();
    }

    @Test
    void noCoordinatesUnrelatedMovementAndCancellationNeverStart() throws Exception {
        long manualOnly = dispatch(false, now.minus(Duration.ofMinutes(20)), now.plus(Duration.ofHours(1)));
        assertThat(get(manualOnly).path("gpsStatus").asText()).isEqualTo("NO_LOCATION");
        parked();
        drive(1, 21);
        assertThat(evaluate(manualOnly)).isZero();
        assertThat(get(manualOnly).path("status").asText()).isEqualTo("ASSIGNED");

        postAs(owner.token(), "/api/v1/dispatches/" + manualOnly + "/cancel", map("reason", "test"))
                .andExpect(status().isOk());
        long withPoints = dispatch(true, now.minus(Duration.ofMinutes(20)), now.plus(Duration.ofHours(1)));
        // origin moved 5 km west: the same movement now happens away from the origin (unrelated to the dispatch)
        jdbc.update("UPDATE dbo.dispatches SET origin_lon = ? WHERE id = ?", O_LON - 0.05, withPoints);
        assertThat(evaluate(withPoints)).isZero();
        assertThat(get(withPoints).path("status").asText()).isEqualTo("ASSIGNED");
        assertThat(get(withPoints).path("gpsStatus").asText()).isEqualTo("PENDING");

        postAs(owner.token(), "/api/v1/dispatches/" + withPoints + "/cancel", map("reason", "test"))
                .andExpect(status().isOk());
        jdbc.update("UPDATE dbo.dispatches SET origin_lon = ? WHERE id = ?", O_LON, withPoints);
        assertThat(evaluate(withPoints)).isZero();
        assertThat(get(withPoints).path("status").asText()).isEqualTo("CANCELLED");

        getAs(owner.token(), "/api/v1/reports/master-trips/999999999").andExpect(status().isNotFound());
        getAs(driverLogin.token(), "/api/v1/reports/master-trips/" + withPoints).andExpect(status().isForbidden());
    }

    @Test
    void destinationNotReachedAfterTheOverdueGrace() throws Exception {
        long id = dispatch(true, now.minus(Duration.ofHours(10)), now.minus(Duration.ofHours(8)));
        postAs(driverLogin.token(), "/api/v1/driver/dispatches/" + id + "/accept", null).andExpect(status().isOk());
        postAs(driverLogin.token(), "/api/v1/driver/dispatches/" + id + "/start", null).andExpect(status().isOk());
        parked();
        drive(1, 10); // leaves, never reaches the destination
        assertThat(evaluate(id)).isEqualTo(1);
        JsonNode d = get(id);
        assertThat(d.path("gpsStatus").asText()).isEqualTo("NOT_REACHED");
        assertThat(d.path("status").asText()).isEqualTo("IN_PROGRESS");
        assertThat(count("SELECT COUNT(*) FROM dbo.notifications WHERE ref_type = 'DISPATCH' AND ref_id = ? AND title LIKE 'Destination not reached%'",
                String.valueOf(id))).isEqualTo(1);
        assertThat(evaluate(id)).isZero(); // notified once
    }

    @Test
    void coordinateValidation() throws Exception {
        postAs(owner.token(), "/api/v1/dispatches", map("driverId", driverId, "deviceId", bus.getId(), "title", "Bad",
                "scheduledStart", now.plus(Duration.ofHours(1)).toString(),
                "scheduledEnd", now.plus(Duration.ofHours(2)).toString(), "originLat", LAT))
                .andExpect(status().isBadRequest());
        postAs(owner.token(), "/api/v1/dispatches", map("driverId", driverId, "deviceId", bus.getId(), "title", "Bad",
                "scheduledStart", now.plus(Duration.ofHours(1)).toString(),
                "scheduledEnd", now.plus(Duration.ofHours(2)).toString(), "originLat", 95.0, "originLon", O_LON))
                .andExpect(status().isBadRequest());
    }
}
