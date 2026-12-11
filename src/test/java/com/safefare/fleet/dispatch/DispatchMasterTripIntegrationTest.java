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
 * Journey and dispatch management: a shift holds several dispatches, GPS detects departure and arrival but only the
 * driver starts and completes a dispatch, vendor trips are associated as segments (partial when the driver started
 * late), and stops between trips are detected for the driver to classify. The GPS job is called directly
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
            pos(t.plusSeconds(s), LAT, O_LON, 0, null);
        }
    }

    /** Drive points k (time t + 600 + 15k, 150k m east of the origin). */
    private void drive(int fromK, int toK) {
        for (int k = fromK; k <= toK; k++) {
            pos(t.plusSeconds(600 + 15L * k), LAT, O_LON + 0.150 * k / KM_PER_LON_DEG, 36, null);
        }
    }

    private void standAtDestination() {
        for (int s = 930; s <= 1530; s += 15) {
            pos(t.plusSeconds(s), LAT, D_LON, 0, null);
        }
    }

    private void pos(Instant time, double lat, double lon, float speed, Boolean accOn) {
        jdbc.update("INSERT INTO dbo.device_positions (tenant_id, device_id, device_time, lat, lon, speed_kmh, acc_on) VALUES (?, ?, ?, ?, ?, ?, ?)",
                owner.tenantId(), bus.getId(), ts(time), lat, lon, speed, accOn);
    }

    /** A vendor trip with its start / end points (end null: still running). */
    private long vendorTrip(Instant start, Instant end, double km, double startLon, Double endLon) {
        return jdbc.queryForObject("""
                INSERT INTO dbo.trips (tenant_id, device_id, start_time, end_time, start_lat, start_lon, end_lat, end_lon,
                                       distance_km, driving_seconds, idle_seconds, stop_count)
                OUTPUT inserted.id VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 600, 0, 0)
                """, Long.class, owner.tenantId(), bus.getId(), ts(start), end == null ? null : ts(end), LAT, startLon,
                endLon == null ? null : LAT, endLon, km);
    }

    private long dispatch(boolean withPoints, Instant start, Instant end) throws Exception {
        return dispatch(driverId, withPoints, start, end, "Depot to Campus");
    }

    private long dispatch(long driver, boolean withPoints, Instant start, Instant end, String title) throws Exception {
        Object body = withPoints
                ? map("driverId", driver, "deviceId", bus.getId(), "title", title, "fromAddress", "Depot",
                "toAddress", "Campus", "scheduledStart", start.toString(), "scheduledEnd", end.toString(),
                "pickupLat", LAT, "pickupLon", O_LON, "destinationLat", LAT, "destinationLon", D_LON,
                "pickupPlaceId", "ChIJ-depot", "destinationPlaceId", "ChIJ-campus",
                "waypoints", List.of(map("lat", LAT, "lon", 78.415, "address", "Midway", "placeId", "ChIJ-mid")),
                "routePolyline", "_p~iF~ps|U_ulLnnqC", "estimatedDistanceM", 3200, "estimatedDurationS", 420)
                : map("driverId", driver, "deviceId", bus.getId(), "title", title, "origin", "Depot",
                "destination", "Campus", "scheduledStart", start.toString(), "scheduledEnd", end.toString());
        return data(postAs(owner.token(), "/api/v1/dispatches", body).andExpect(status().isCreated())).path("id").asLong();
    }

    private JsonNode get(long id) throws Exception {
        return data(getAs(owner.token(), "/api/v1/dispatches/" + id).andExpect(status().isOk()));
    }

    private JsonNode journey(long id) throws Exception {
        return data(getAs(owner.token(), "/api/v1/dispatches/" + id + "/journey").andExpect(status().isOk()));
    }

    private int evaluate(long id) {
        return gps.evaluate(owner.tenantId(), id, now);
    }

    private long startShift() throws Exception {
        return data(postAs(driverLogin.token(), "/api/v1/driver/shifts/start", null).andExpect(status().isCreated()))
                .path("id").asLong();
    }

    private void acceptAndStart(long id) throws Exception {
        postAs(driverLogin.token(), "/api/v1/driver/dispatches/" + id + "/accept", null).andExpect(status().isOk());
        postAs(driverLogin.token(), "/api/v1/driver/dispatches/" + id + "/start", null).andExpect(status().isOk());
    }

    /** As if the driver had pressed Start Trip at {@code at} (the track fixtures lie in the past). */
    private void startedAt(long id, Instant at) {
        jdbc.update("UPDATE dbo.dispatches SET started_at = ?, driver_started_at = ? WHERE id = ?", ts(at), ts(at), id);
    }

    // -------------------------------------------------------------------------------------------------

    @Test
    void shiftWithTwoDispatchesArrivalIsDetectedButOnlyTheDriverCompletes() throws Exception {
        long id = dispatch(true, now.minus(Duration.ofMinutes(20)), now.plus(Duration.ofHours(2)));
        JsonNode d = get(id);
        assertThat(d.path("origin").asText()).isEqualTo("Depot"); // fromAddress alias
        assertThat(d.path("originLat").asDouble()).isEqualTo(LAT); // pickupLat alias
        assertThat(d.path("originPlaceId").asText()).isEqualTo("ChIJ-depot");
        assertThat(d.path("destinationPlaceId").asText()).isEqualTo("ChIJ-campus");
        assertThat(d.at("/waypoints/0/placeId").asText()).isEqualTo("ChIJ-mid");
        assertThat(d.path("estimatedDistanceM").asInt()).isEqualTo(3200);
        assertThat(d.path("arrivalStatus").isNull()).isTrue();

        // a trip cannot start without a shift
        postAs(driverLogin.token(), "/api/v1/driver/dispatches/" + id + "/accept", null).andExpect(status().isOk());
        postAs(driverLogin.token(), "/api/v1/driver/dispatches/" + id + "/start", null).andExpect(status().isConflict());
        long shiftId = startShift();
        postAs(driverLogin.token(), "/api/v1/driver/dispatches/" + id + "/start", null).andExpect(status().isOk());
        assertThat(get(id).path("shiftId").asLong()).isEqualTo(shiftId);
        Instant start = t.plusSeconds(600);
        startedAt(id, start);

        // the journey: departs, drives 3.15 km, stands at the destination
        long gpsTrip = vendorTrip(t.plusSeconds(615), t.plusSeconds(915), 3.0, O_LON + 0.15 / KM_PER_LON_DEG, D_LON);
        parked();
        drive(1, 21);
        standAtDestination();
        assertThat(evaluate(id)).isEqualTo(2); // departure time + arrival detected
        d = get(id);
        Instant arrival = t.plusSeconds(900); // first point within 200 m of the destination
        assertThat(d.path("status").asText()).isEqualTo("IN_PROGRESS");
        assertThat(d.path("arrivalStatus").asText()).isEqualTo("DETECTED");
        assertThat(Instant.parse(d.path("arrivalDetectedAt").asText())).isEqualTo(arrival);
        assertThat(Instant.parse(d.path("systemStartedAt").asText())).isEqualTo(t.plusSeconds(630));
        assertThat(d.path("gpsStatus").asText()).isEqualTo("ARRIVED");
        assertThat(d.path("completedAt").isNull()).isTrue();
        String arrivalNote = "SELECT COUNT(*) FROM dbo.notifications WHERE user_id = ? AND ref_type = 'DISPATCH' AND ref_id = ? AND title LIKE 'You have reached%'";
        assertThat(count(arrivalNote, driverLogin.user().getId(), String.valueOf(id))).isEqualTo(1);
        assertThat(evaluate(id)).isZero(); // asked once
        assertThat(count(arrivalNote, driverLogin.user().getId(), String.valueOf(id))).isEqualTo(1);

        // Not yet: stays in progress; standing on at the destination is not a new arrival
        postAs(driverLogin.token(), "/api/v1/driver/dispatches/" + id + "/arrival/not-yet", null)
                .andExpect(status().isOk());
        assertThat(get(id).path("arrivalStatus").asText()).isEqualTo("NOT_YET");
        assertThat(evaluate(id)).isZero();
        assertThat(get(id).path("arrivalStatus").asText()).isEqualTo("NOT_YET");
        postAs(driverLogin.token(), "/api/v1/driver/dispatches/" + id + "/arrival/not-yet", null)
                .andExpect(status().isConflict());

        // the shift cannot end while the trip is in progress; completing the trip keeps the shift open
        postAs(driverLogin.token(), "/api/v1/driver/shifts/end", null).andExpect(status().isConflict());
        postAs(driverLogin.token(), "/api/v1/driver/dispatches/" + id + "/complete", null).andExpect(status().isOk());
        d = get(id);
        assertThat(d.path("status").asText()).isEqualTo("COMPLETED");
        assertThat(d.path("completionMethod").asText()).isEqualTo("MANUAL");
        assertThat(d.path("arrivalStatus").asText()).isEqualTo("CONFIRMED");
        JsonNode shift = data(getAs(driverLogin.token(), "/api/v1/driver/shifts/current").andExpect(status().isOk()));
        assertThat(shift.path("open").asBoolean()).isTrue();
        assertThat(shift.at("/dispatches/0/id").asLong()).isEqualTo(id);
        assertThat(shift.path("activeDispatchId").isNull()).isTrue();

        // journey detail: the trip inside the coverage is LINKED and counted in full
        JsonNode j = journey(id);
        assertThat(j.at("/shift/id").asLong()).isEqualTo(shiftId);
        assertThat(j.at("/tripSegments/0/tripId").asLong()).isEqualTo(gpsTrip);
        assertThat(j.at("/tripSegments/0/status").asText()).isEqualTo("LINKED");
        assertThat(j.at("/tripSegments/0/matchType").asText()).isEqualTo("TIME_OVERLAP");
        assertThat(j.at("/summary/distanceKm").asDouble()).isEqualTo(3.0);
        assertThat(j.at("/summary/distanceComplete").asBoolean()).isTrue();
        assertThat(j.at("/summary/tripSegmentCount").asInt()).isEqualTo(1);
        assertThat(j.at("/summary/arrivalStatus").asText()).isEqualTo("CONFIRMED");
        assertThat(j.at("/summary/plannedDistanceM").asInt()).isEqualTo(3200);
        assertThat(j.at("/route/storedPointCount").asInt()).isPositive();
        assertThat(j.at("/route/plannedPolyline").asText()).isEqualTo("_p~iF~ps|U_ulLnnqC");
        assertThat(evaluate(id)).isZero(); // repeated runs change nothing
        assertThat(count("SELECT COUNT(*) FROM dbo.dispatch_trip_segments WHERE dispatch_id = ?", id)).isEqualTo(1);

        // the master trip report still works over the GPS window
        JsonNode r = data(getAs(owner.token(), "/api/v1/reports/master-trips/" + id).andExpect(status().isOk()));
        assertThat(r.at("/totals/gpsTripCount").asInt()).isEqualTo(1);
        assertThat(r.at("/gpsTrips/0/linkedDispatchId").asLong()).isEqualTo(id);

        // a second dispatch in the same shift, then the shift ends
        long second = dispatch(driverId, false, now.plus(Duration.ofHours(3)), now.plus(Duration.ofHours(4)), "Campus to Depot");
        acceptAndStart(second);
        assertThat(get(second).path("shiftId").asLong()).isEqualTo(shiftId);
        postAs(driverLogin.token(), "/api/v1/driver/dispatches/" + second + "/complete", null).andExpect(status().isOk());
        assertThat(get(second).path("arrivalStatus").isNull()).isTrue(); // completed without GPS
        postAs(driverLogin.token(), "/api/v1/driver/shifts/end", null).andExpect(status().isOk());
        JsonNode ofShift = body(getAs(owner.token(), "/api/v1/dispatches", "shiftId", String.valueOf(shiftId),
                "to", now.plus(Duration.ofDays(1)).toString()).andExpect(status().isOk()));
        assertThat(ofShift.at("/total").asInt()).isEqualTo(2);
        body(getAs(driverLogin.token(), "/api/v1/driver/dispatches", "shiftId", String.valueOf(shiftId))
                .andExpect(status().isOk()));
    }

    @Test
    void lateShiftStartAssociatesTheRunningVendorTripAsPartial() throws Exception {
        long id = dispatch(true, now.minus(Duration.ofMinutes(20)), now.plus(Duration.ofHours(2)));
        long running = vendorTrip(t.plusSeconds(615), null, 2.25, O_LON + 0.15 / KM_PER_LON_DEG, null);

        // the vehicle leaves the origin before the driver starts anything: reminded once, nothing is started
        parked();
        drive(1, 15);
        assertThat(evaluate(id)).isEqualTo(1);
        JsonNode d = get(id);
        assertThat(d.path("status").asText()).isEqualTo("ASSIGNED");
        assertThat(d.path("gpsStatus").asText()).isEqualTo("DEPARTED");
        assertThat(d.path("startedAt").isNull()).isTrue();
        assertThat(evaluate(id)).isZero();
        assertThat(count("SELECT COUNT(*) FROM dbo.notifications WHERE user_id = ? AND ref_id = ? AND title LIKE 'Start your trip%'",
                driverLogin.user().getId(), String.valueOf(id))).isEqualTo(1);

        // the shift starts although the vehicle is already on a vendor trip, and reports it
        JsonNode shift = data(postAs(driverLogin.token(), "/api/v1/driver/shifts/start", map("deviceId", bus.getId()))
                .andExpect(status().isCreated()));
        assertThat(shift.at("/activeVendorTrip/tripId").asLong()).isEqualTo(running);
        assertThat(shift.at("/activeVendorTrip/startedBeforeShift").asBoolean()).isTrue();

        // Start Trip: the running trip becomes a partial segment counted from now; its own times are kept
        acceptAndStart(id);
        d = get(id);
        Instant driverStart = Instant.parse(d.path("driverStartedAt").asText());
        JsonNode j = journey(id);
        assertThat(j.at("/tripSegments/0/tripId").asLong()).isEqualTo(running);
        assertThat(j.at("/tripSegments/0/status").asText()).isEqualTo("PARTIAL");
        assertThat(j.at("/tripSegments/0/matchType").asText()).isEqualTo("ACTIVE_AT_START");
        assertThat(Instant.parse(j.at("/tripSegments/0/tripStartTime").asText())).isEqualTo(t.plusSeconds(615));
        assertThat(Instant.parse(j.at("/tripSegments/0/coverageStart").asText())).isEqualTo(driverStart);
        assertThat(j.at("/tripSegments/0/countedDistanceKm").isNull()).isTrue(); // pre-dispatch distance not counted
        assertThat(j.at("/summary/distanceComplete").asBoolean()).isFalse();
        assertThat(count("SELECT COUNT(*) FROM dbo.trips WHERE id = ? AND start_time = ? AND end_time IS NULL",
                running, ts(t.plusSeconds(615)))).isEqualTo(1);

        // GPS after the start (driving north, away from the destination) isolates the part inside the dispatch
        Instant later = driverStart.plusSeconds(601);
        for (int k = 0; k <= 39; k++) {
            pos(driverStart.plusSeconds(5 + 15L * k), LAT + 0.150 * k / 111.32, O_LON + 2.25 / KM_PER_LON_DEG, 36, true);
        }
        gps.evaluate(owner.tenantId(), id, later);
        JsonNode seg = journey(id).at("/tripSegments/0");
        assertThat(seg.path("status").asText()).isEqualTo("PARTIAL");
        assertThat(seg.path("distanceIsolated").asBoolean()).isTrue();
        assertThat(seg.path("countedDistanceKm").asDouble()).isCloseTo(5.85, within(0.05));
        assertThat(seg.path("countedSeconds").asInt()).isEqualTo(601);
    }

    @Test
    void stopsBetweenTripsAreDetectedClassifiedAndAmbiguousTripsGoToReview() throws Exception {
        long id = dispatch(false, now.minus(Duration.ofHours(3)), now.plus(Duration.ofHours(1)));
        startShift();
        acceptAndStart(id);
        Instant s = now.minus(Duration.ofHours(2));
        startedAt(id, s);
        double here = O_LON + 0.05;
        long t1 = vendorTrip(s.plus(Duration.ofMinutes(10)), s.plus(Duration.ofMinutes(30)), 8.0, O_LON, here);
        long t2 = vendorTrip(s.plus(Duration.ofMinutes(50)), s.plus(Duration.ofMinutes(70)), 6.0, here, here + 0.03);
        long t3 = vendorTrip(s.plus(Duration.ofMinutes(100)), s.plus(Duration.ofMinutes(110)), 4.0, here + 0.08, here + 0.1);
        for (int m = 31; m < 50; m++) {
            pos(s.plus(Duration.ofMinutes(m)), LAT, here, 0, false); // parked, engine off, between t1 and t2
        }
        evaluate(id); // between t2 and t3 no GPS, and t3 begins about 5 km further

        JsonNode j = journey(id);
        assertThat(j.at("/tripSegments").size()).isEqualTo(3);
        assertThat(j.at("/stops").size()).isEqualTo(2);
        JsonNode stop = j.at("/stops/0");
        assertThat(stop.path("prevTripId").asLong()).isEqualTo(t1);
        assertThat(stop.path("kind").asText()).isEqualTo("STOP");
        assertThat(stop.path("status").asText()).isEqualTo("DETECTED"); // never confirmed automatically
        assertThat(stop.path("durationSeconds").asInt()).isEqualTo(1200);
        assertThat(stop.path("engineOffSeconds").asInt()).isPositive();
        assertThat(stop.path("locationSource").asText()).isEqualTo("GPS");
        JsonNode gap = j.at("/stops/1");
        assertThat(gap.path("prevTripId").asLong()).isEqualTo(t2);
        assertThat(gap.path("kind").asText()).isEqualTo("TRACKING_GAP");
        assertThat(j.at("/summary/stopCount").asInt()).isEqualTo(1);
        assertThat(j.at("/summary/unconfirmedStopCount").asInt()).isEqualTo(1);
        assertThat(j.at("/summary/trackingGapCount").asInt()).isEqualTo(1);
        assertThat(j.at("/summary/distanceKm").asDouble()).isEqualTo(18.0);

        // the driver confirms the stop with a category
        String url = "/api/v1/driver/dispatches/" + id + "/stops/" + stop.path("id").asLong();
        putAs(driverLogin.token(), url, map("status", "CONFIRMED")).andExpect(status().isBadRequest());
        putAs(driverLogin.token(), url, map("status", "CONFIRMED", "category", "FOOD", "note", "Lunch"))
                .andExpect(status().isOk());
        evaluate(id); // re-association keeps the answer
        j = journey(id);
        assertThat(j.at("/stops/0/status").asText()).isEqualTo("CONFIRMED");
        assertThat(j.at("/stops/0/category").asText()).isEqualTo("FOOD");
        assertThat(j.at("/summary/stopsByCategory/FOOD").asInt()).isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM dbo.dispatch_stops WHERE dispatch_id = ?", id)).isEqualTo(2);

        // another driver's dispatch on the same vehicle overlapping t2 and t3: those segments need a decision
        Session other = driverUser(owner, "otherdriver");
        long otherDriver = driver(owner, "Other Driver", other.user().getId(), LocalDate.now(ZoneOffset.UTC).plusYears(1));
        long overlapping = dispatch(otherDriver, false, now.plus(Duration.ofHours(5)), now.plus(Duration.ofHours(6)), "Overlap");
        jdbc.update("UPDATE dbo.dispatches SET status = 'IN_PROGRESS', started_at = ?, driver_started_at = ? WHERE id = ?",
                ts(s.plus(Duration.ofMinutes(60))), ts(s.plus(Duration.ofMinutes(60))), overlapping);
        j = data(postAs(owner.token(), "/api/v1/dispatches/" + id + "/journey/reconcile", null).andExpect(status().isOk()));
        assertThat(j.at("/tripSegments/0/status").asText()).isEqualTo("LINKED");
        assertThat(j.at("/tripSegments/1/status").asText()).isEqualTo("REVIEW");
        assertThat(j.at("/tripSegments/1/reviewReason").asText()).contains("#" + overlapping);
        assertThat(j.at("/summary/distanceComplete").asBoolean()).isFalse();
        JsonNode queue = body(getAs(owner.token(), "/api/v1/dispatches/trip-segments/review").andExpect(status().isOk()));
        List<Long> queued = new ArrayList<>();
        queue.at("/data").forEach(q -> queued.add(q.path("id").asLong()));
        long t2Segment = j.at("/tripSegments/1/id").asLong();
        assertThat(queued).contains(t2Segment);

        postAs(owner.token(), "/api/v1/dispatches/" + id + "/trip-segments/" + t2Segment + "/resolve",
                map("decision", "REJECT", "note", "Belongs to the other trip")).andExpect(status().isOk());
        evaluate(id);
        j = journey(id);
        assertThat(j.at("/tripSegments/1/status").asText()).isEqualTo("REJECTED");
        assertThat(j.at("/tripSegments/1/tripId").asLong()).isEqualTo(t2);
        assertThat(j.at("/tripSegments/2/tripId").asLong()).isEqualTo(t3);
        // t2 no longer bounds a stop: the confirmed interval after t1 now runs to t3 and keeps its answer, and the
        // undecided interval after t2 is gone. The vehicle reached t3's start 8 km away: now a tracking gap.
        assertThat(j.at("/stops").size()).isEqualTo(1);
        assertThat(j.at("/stops/0/prevTripId").asLong()).isEqualTo(t1);
        assertThat(j.at("/stops/0/nextTripId").asLong()).isEqualTo(t3);
        assertThat(j.at("/stops/0/status").asText()).isEqualTo("CONFIRMED");
        assertThat(j.at("/stops/0/category").asText()).isEqualTo("FOOD");
        assertThat(j.at("/stops/0/kind").asText()).isEqualTo("TRACKING_GAP");
    }

    @Test
    void destinationNotReachedAfterTheOverdueGrace() throws Exception {
        long id = dispatch(true, now.minus(Duration.ofHours(10)), now.minus(Duration.ofHours(8)));
        startShift();
        acceptAndStart(id);
        parked();
        drive(1, 10); // leaves, never reaches the destination
        assertThat(evaluate(id)).isEqualTo(1);
        JsonNode d = get(id);
        assertThat(d.path("gpsStatus").asText()).isEqualTo("NOT_REACHED");
        assertThat(d.path("status").asText()).isEqualTo("IN_PROGRESS");
        assertThat(count("SELECT COUNT(*) FROM dbo.notifications WHERE ref_type = 'DISPATCH' AND ref_id = ? AND title LIKE 'Destination not reached%'",
                String.valueOf(id))).isEqualTo(1);
        assertThat(evaluate(id)).isZero(); // notified once
        // manual completion stays available without an arrival
        postAs(driverLogin.token(), "/api/v1/driver/dispatches/" + id + "/complete", null).andExpect(status().isOk());
        assertThat(get(id).path("status").asText()).isEqualTo("COMPLETED");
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
        getAs(driverLogin.token(), "/api/v1/dispatches/" + withPoints + "/journey").andExpect(status().isForbidden());
    }

    @Test
    void coordinateAndRouteValidation() throws Exception {
        Object base = map("driverId", driverId, "deviceId", bus.getId(), "title", "Bad",
                "scheduledStart", now.plus(Duration.ofHours(1)).toString(),
                "scheduledEnd", now.plus(Duration.ofHours(2)).toString());
        postAs(owner.token(), "/api/v1/dispatches", with(base, "originLat", LAT)).andExpect(status().isBadRequest());
        postAs(owner.token(), "/api/v1/dispatches", with(with(base, "originLat", 95.0), "originLon", O_LON))
                .andExpect(status().isBadRequest());
        postAs(owner.token(), "/api/v1/dispatches", with(base, "destinationDwellSeconds", 5)).andExpect(status().isBadRequest());
        postAs(owner.token(), "/api/v1/dispatches", with(base, "waypoints", List.of(map("lat", LAT))))
                .andExpect(status().isBadRequest());
        postAs(owner.token(), "/api/v1/dispatches", with(base, "estimatedDistanceM", -1)).andExpect(status().isBadRequest());
    }

    @SuppressWarnings("unchecked")
    private static Object with(Object body, String key, Object value) {
        java.util.Map<String, Object> copy = new java.util.HashMap<>((java.util.Map<String, Object>) body);
        copy.put(key, value);
        return copy;
    }
}
