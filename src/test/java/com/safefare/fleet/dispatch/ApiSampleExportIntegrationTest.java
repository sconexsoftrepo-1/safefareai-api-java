package com.safefare.fleet.dispatch;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.safefare.fleet.asset.Device;
import com.safefare.fleet.reference.AlarmType;
import com.safefare.fleet.report.MasterTripReportService;
import com.safefare.fleet.report.TripReportService;
import com.safefare.fleet.support.OperationsTestBase;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.ResultActions;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;

import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Records real responses of the journey / dispatch / master trip APIs as sample JSON files for the frontend and mobile
 * teams. Runs the whole workflow through the HTTP API in the rolled-back test transaction, so nothing is kept.
 * Opt-in: {@code mvnw test -Dtest=ApiSampleExportIntegrationTest -Dsamples.export=docs/samples}; with
 * {@code -Dsamples.realMasterTrip=<tenantId>:<dispatchId>} it also writes the master trip report of a real dispatch.
 */
@EnabledIfSystemProperty(named = "samples.export", matches = ".+")
class ApiSampleExportIntegrationTest extends OperationsTestBase {

    private static final double LAT = 17.4401;
    private static final double O_LON = 78.3489;
    private static final double KM_PER_LON_DEG = 111.32 * Math.cos(Math.toRadians(LAT));
    private static final double D_LON = O_LON + 3.19 / KM_PER_LON_DEG;
    private static final int OVERSPEED = 990901;
    private static final int PHONE = 990902;

    @Autowired
    DispatchGpsService gps;
    @Autowired
    MasterTripReportService masterTrips;

    private Path dir;
    private Session owner;
    private Device bus;

    private double lon(double km) {
        return O_LON + km / KM_PER_LON_DEG;
    }

    private void pos(Device d, Instant time, double lon, float speed, Boolean acc) {
        jdbc.update("INSERT INTO dbo.device_positions (tenant_id, device_id, device_time, lat, lon, speed_kmh, acc_on) VALUES (?, ?, ?, ?, ?, ?, ?)",
                owner.tenantId(), d.getId(), ts(time), LAT, lon, speed, acc);
    }

    private long vendorTrip(Device d, Instant start, Instant end, double km, double startLon, Double endLon) {
        return jdbc.queryForObject("""
                INSERT INTO dbo.trips (tenant_id, device_id, start_time, end_time, start_lat, start_lon, end_lat, end_lon,
                                       distance_km, driving_seconds, idle_seconds, max_speed_kmh, avg_speed_kmh, stop_count)
                OUTPUT inserted.id VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 0, 42, 36, 0)
                """, Long.class, owner.tenantId(), d.getId(), ts(start), end == null ? null : ts(end), LAT, startLon,
                endLon == null ? null : LAT, endLon, km, end == null ? 0 : (int) Duration.between(start, end).getSeconds());
    }

    private JsonNode save(String name, ResultActions result) throws Exception {
        JsonNode body = body(result);
        write(name, body);
        return body;
    }

    private void write(String name, JsonNode body) throws Exception {
        Files.writeString(dir.resolve(name + ".json"),
                json.copy().enable(SerializationFeature.INDENT_OUTPUT).writeValueAsString(body));
    }

    private Object dispatchBody(long driverId, long deviceId, Instant start, Instant end, String title, boolean points) {
        return points
                ? map("driverId", driverId, "deviceId", deviceId, "title", title,
                "fromAddress", "Gachibowli Bus Depot, Hyderabad", "toAddress", "HITEC City Campus, Madhapur",
                "scheduledStart", start.toString(), "scheduledEnd", end.toString(),
                "reportingTime", start.minus(Duration.ofMinutes(15)).toString(),
                "pickupLat", LAT, "pickupLon", O_LON, "pickupPlaceId", "ChIJx9Lr6tqTyzsRgo2f0Rhz5j0",
                "destinationLat", LAT, "destinationLon", D_LON, "destinationPlaceId", "ChIJ3S-JXmeTyzsRVT5tkAVLwWE",
                "waypoints", List.of(map("lat", LAT, "lon", lon(1.5), "address", "Indira Nagar stop",
                        "placeId", "ChIJk3e8rP6TyzsR3wqk0u6aS7Y")),
                "routePolyline", "ye~iBqrr~MAoPCoUEiR", "estimatedDistanceM", 3200, "estimatedDurationS", 900,
                "destinationRadiusM", 200, "destinationDwellSeconds", 120,
                "routeNotes", "Pick up staff at Indira Nagar", "instructions", "Drive carefully near the school zone")
                : map("driverId", driverId, "deviceId", deviceId, "title", title, "origin", "HITEC City Campus",
                "destination", "Gachibowli Bus Depot", "scheduledStart", start.toString(), "scheduledEnd", end.toString());
    }

    @Test
    void export() throws Exception {
        dir = Path.of(System.getProperty("samples.export"));
        Files.createDirectories(dir);
        owner = session("FLEET OWNER");
        Session driverLogin = driverUser(owner, "ravi.kumar");
        bus = device(owner, "TS09 UB 4521");
        long driverId = driver(owner, "Ravi Kumar", driverLogin.user().getId(), LocalDate.now(ZoneOffset.UTC).plusYears(2));
        alarmType(OVERSPEED, "Overspeed", AlarmType.CATEGORY_GENERAL, (short) 2);
        alarmType(PHONE, "Phone call while driving", (short) 4, (short) 3);
        Instant now = now();
        Instant s = now.minus(Duration.ofMinutes(90));

        // ---- dispatch create, start rules -------------------------------------------------------------
        long d1 = save("01-POST-dispatches", postAs(owner.token(), "/api/v1/dispatches",
                dispatchBody(driverId, bus.getId(), now.minus(Duration.ofMinutes(100)), now.plus(Duration.ofHours(1)),
                        "Depot to HITEC City (morning run)", true)).andExpect(status().isCreated())).at("/data/id").asLong();
        long d2 = data(postAs(owner.token(), "/api/v1/dispatches", dispatchBody(driverId, bus.getId(),
                now.plus(Duration.ofHours(2)), now.plus(Duration.ofHours(3)), "HITEC City to Depot (return)", false))
                .andExpect(status().isCreated())).path("id").asLong();
        save("02-GET-driver-assignment-upcoming", getAs(driverLogin.token(), "/api/v1/driver/assignment")
                .andExpect(status().isOk()));
        save("03-POST-driver-dispatch-accept", postAs(driverLogin.token(), "/api/v1/driver/dispatches/" + d1 + "/accept", null)
                .andExpect(status().isOk()));
        save("04-ERROR-409-start-without-shift", postAs(driverLogin.token(), "/api/v1/driver/dispatches/" + d1 + "/start", null)
                .andExpect(status().isConflict()));
        save("05-POST-driver-shifts-start", postAs(driverLogin.token(), "/api/v1/driver/shifts/start",
                map("deviceId", bus.getId(), "lat", LAT, "lon", O_LON, "odometerKm", 48210.5, "note", "Morning shift"))
                .andExpect(status().isCreated()));
        save("06-POST-driver-dispatch-start", postAs(driverLogin.token(), "/api/v1/driver/dispatches/" + d1 + "/start", null)
                .andExpect(status().isOk()));
        jdbc.update("UPDATE dbo.dispatches SET started_at = ?, driver_started_at = ? WHERE id = ?", ts(s), ts(s), d1);

        // ---- the journey: two vendor trips with a 20-minute stop, then the destination -----------------
        for (int sec = -600; sec <= 0; sec += 15) {
            pos(bus, s.plusSeconds(sec), O_LON, 0, true);
        }
        for (int k = 1; k <= 10; k++) {
            pos(bus, s.plusSeconds(15L * k), lon(0.15 * k), 36, true);
        }
        for (int sec = 210; sec < 1350; sec += 60) {
            pos(bus, s.plusSeconds(sec), lon(1.5), 0, false); // engine off at Indira Nagar
        }
        for (int k = 11; k <= 21; k++) {
            pos(bus, s.plusSeconds(1350 + 15L * (k - 10)), lon(0.15 * k), 38, true);
        }
        for (int sec = 1530; sec <= 2130; sec += 15) {
            pos(bus, s.plusSeconds(sec), D_LON, 0, true);
        }
        vendorTrip(bus, s.plusSeconds(15), s.plusSeconds(150), 1.35, lon(0.15), lon(1.5));
        long t2 = vendorTrip(bus, s.plusSeconds(1365), s.plusSeconds(1515), 1.5, lon(1.65), lon(3.15));
        alarm(owner, bus.getId(), OVERSPEED, s.plusSeconds(120), 2);
        long phone = alarm(owner, bus.getId(), PHONE, s.plusSeconds(1420), 3);
        alarmMedia(owner, phone, s.plusSeconds(1420), "IMAGE", "https://y.gpstracktech.com/workoss/adas/sample-phone.jpg");
        long fence = jdbc.queryForObject("INSERT INTO dbo.geofences (tenant_id, name, shape_type) OUTPUT inserted.id VALUES (?, 'School zone - Indira Nagar', 'AREA')",
                Long.class, owner.tenantId());
        jdbc.update("INSERT INTO dbo.geofence_events (tenant_id, geofence_id, device_id, event_type, event_time, lat, lon, speed_kmh) VALUES (?, ?, ?, 'ENTER', ?, ?, ?, 32)",
                owner.tenantId(), fence, bus.getId(), ts(s.plusSeconds(135)), LAT, lon(1.35));
        jdbc.update("INSERT INTO dbo.geofence_events (tenant_id, geofence_id, device_id, event_type, event_time, lat, lon, speed_kmh, duration_sec) VALUES (?, ?, ?, 'EXIT', ?, ?, ?, 35, 1245)",
                owner.tenantId(), fence, bus.getId(), ts(s.plusSeconds(1380)), LAT, lon(1.8));
        jdbc.update("""
                INSERT INTO dbo.device_media (tenant_id, device_id, channel, media_type, trigger_type, captured_at, lat, lon, file_path)
                VALUES (?, ?, 1, 0, 1, ?, ?, ?, '/workoss/media/sample-cabin.jpg')""",
                owner.tenantId(), bus.getId(), ts(s.plusSeconds(600)), LAT, lon(1.5));
        postAs(driverLogin.token(), "/api/v1/driver/checklists", map("dispatchId", d1, "deviceId", bus.getId(),
                "items", com.safefare.fleet.workforce.WorkforceService.CHECKLIST.stream()
                        .map(i -> map("key", i.key(), "passed", !"FIRST_AID".equals(i.key()))).toList(),
                "note", "First-aid kit missing")).andExpect(status().isCreated());
        gps.evaluate(owner.tenantId(), d1, now);

        save("07-GET-driver-dispatch-arrival-detected", getAs(driverLogin.token(), "/api/v1/driver/dispatches/" + d1)
                .andExpect(status().isOk()));
        save("08-GET-notifications-type-DISPATCH", getAs(driverLogin.token(), "/api/v1/notifications",
                "type", "DISPATCH", "unreadOnly", "true").andExpect(status().isOk()));
        save("09-POST-driver-arrival-not-yet", postAs(driverLogin.token(), "/api/v1/driver/dispatches/" + d1 + "/arrival/not-yet", null)
                .andExpect(status().isOk()));
        save("10-ERROR-409-not-yet-twice", postAs(driverLogin.token(), "/api/v1/driver/dispatches/" + d1 + "/arrival/not-yet", null)
                .andExpect(status().isConflict()));
        save("11-ERROR-409-end-shift-trip-in-progress", postAs(driverLogin.token(), "/api/v1/driver/shifts/end", null)
                .andExpect(status().isConflict()));
        JsonNode journey = save("12-GET-dispatch-journey-in-progress", getAs(owner.token(), "/api/v1/dispatches/" + d1 + "/journey")
                .andExpect(status().isOk()));
        long stopId = journey.at("/data/stops/0/id").asLong();
        save("13-ERROR-400-confirm-stop-without-category", putAs(driverLogin.token(),
                "/api/v1/driver/dispatches/" + d1 + "/stops/" + stopId, map("status", "CONFIRMED"))
                .andExpect(status().isBadRequest()));
        save("14-PUT-driver-dispatch-stop-classify", putAs(driverLogin.token(),
                "/api/v1/driver/dispatches/" + d1 + "/stops/" + stopId,
                map("status", "CONFIRMED", "category", "REST", "note", "Waited for staff pickup")).andExpect(status().isOk()));
        save("15-POST-driver-dispatch-complete", postAs(driverLogin.token(), "/api/v1/driver/dispatches/" + d1 + "/complete", null)
                .andExpect(status().isOk()));
        save("16-GET-driver-shifts-current", getAs(driverLogin.token(), "/api/v1/driver/shifts/current")
                .andExpect(status().isOk()));
        save("17-GET-driver-dispatch-journey-completed", getAs(driverLogin.token(), "/api/v1/driver/dispatches/" + d1 + "/journey")
                .andExpect(status().isOk()));
        save("18-GET-reports-master-trips-list", getAs(owner.token(), "/api/v1/reports/master-trips",
                "deviceId", bus.getId().toString()).andExpect(status().isOk()));
        save("19-GET-reports-master-trip-detail", getAs(owner.token(), "/api/v1/reports/master-trips/" + d1,
                "maxRoutePoints", "20").andExpect(status().isOk()));
        save("20-GET-reports-trip-detail-single", getAs(owner.token(), "/api/v1/reports/trips/" + t2,
                "maxRoutePoints", "20").andExpect(status().isOk()));

        // ---- ambiguous segment: another dispatch of the same bus overlapping the second trip -------------
        Session other = driverUser(owner, "suresh.babu");
        long otherDriver = driver(owner, "Suresh Babu", other.user().getId(), LocalDate.now(ZoneOffset.UTC).plusYears(2));
        long overlap = data(postAs(owner.token(), "/api/v1/dispatches", dispatchBody(otherDriver, bus.getId(),
                now.plus(Duration.ofHours(5)), now.plus(Duration.ofHours(6)), "Charter (entered late)", false))
                .andExpect(status().isCreated())).path("id").asLong();
        jdbc.update("UPDATE dbo.dispatches SET status = 'IN_PROGRESS', started_at = ?, driver_started_at = ? WHERE id = ?",
                ts(s.plusSeconds(1400)), ts(s.plusSeconds(1400)), overlap);
        JsonNode reconciled = save("21-POST-dispatch-journey-reconcile-review", postAs(owner.token(),
                "/api/v1/dispatches/" + d1 + "/journey/reconcile", null).andExpect(status().isOk()));
        save("22-GET-dispatches-trip-segments-review", getAs(owner.token(), "/api/v1/dispatches/trip-segments/review",
                "pageNumber", "1", "pageSize", "20").andExpect(status().isOk()));
        long reviewSegment = reconciled.at("/data/tripSegments/1/id").asLong();
        save("23-POST-dispatch-trip-segment-resolve", postAs(owner.token(),
                "/api/v1/dispatches/" + d1 + "/trip-segments/" + reviewSegment + "/resolve",
                map("decision", "ACCEPT", "note", "The charter was entered by mistake; trip belongs to the morning run"))
                .andExpect(status().isOk()));
        save("24-PUT-dispatch-stop-classify-admin", putAs(owner.token(), "/api/v1/dispatches/" + d1 + "/stops/" + stopId,
                map("status", "CONFIRMED", "category", "FOOD", "note", "Corrected by dispatcher")).andExpect(status().isOk()));
        jdbc.update("UPDATE dbo.dispatches SET status = 'CANCELLED' WHERE id = ?", overlap);

        // ---- a second dispatch in the same shift, then the shift ends ------------------------------------
        postAs(driverLogin.token(), "/api/v1/driver/dispatches/" + d2 + "/accept", null).andExpect(status().isOk());
        postAs(driverLogin.token(), "/api/v1/driver/dispatches/" + d2 + "/start", null).andExpect(status().isOk());
        save("25-POST-driver-dispatch-complete-without-gps", postAs(driverLogin.token(),
                "/api/v1/driver/dispatches/" + d2 + "/complete", null).andExpect(status().isOk()));
        long shiftId = data(getAs(driverLogin.token(), "/api/v1/driver/shifts/current")).path("id").asLong();
        save("26-POST-driver-shifts-end", postAs(driverLogin.token(), "/api/v1/driver/shifts/end",
                map("odometerKm", 48216.3, "note", "Done")).andExpect(status().isOk()));
        save("27-GET-dispatches-by-shift", getAs(owner.token(), "/api/v1/dispatches", "shiftId", String.valueOf(shiftId))
                .andExpect(status().isOk()));
        save("28-GET-driver-dispatches-by-shift", getAs(driverLogin.token(), "/api/v1/driver/dispatches",
                "shiftId", String.valueOf(shiftId)).andExpect(status().isOk()));

        // ---- late shift start: the bus is already on a vendor trip ---------------------------------------
        Session lateLogin = driverUser(owner, "anil.reddy");
        long lateDriver = driver(owner, "Anil Reddy", lateLogin.user().getId(), LocalDate.now(ZoneOffset.UTC).plusYears(2));
        Device bus2 = device(owner, "TS09 UB 7788");
        long d3 = data(postAs(owner.token(), "/api/v1/dispatches", dispatchBody(lateDriver, bus2.getId(),
                now.minus(Duration.ofMinutes(30)), now.plus(Duration.ofHours(2)), "Depot to HITEC City (late start)", true))
                .andExpect(status().isCreated())).path("id").asLong();
        vendorTrip(bus2, now.minus(Duration.ofMinutes(12)), null, 4.2, O_LON, null);
        save("29-POST-driver-shifts-start-late-active-vendor-trip", postAs(lateLogin.token(), "/api/v1/driver/shifts/start",
                map("deviceId", bus2.getId())).andExpect(status().isCreated()));
        postAs(lateLogin.token(), "/api/v1/driver/dispatches/" + d3 + "/accept", null).andExpect(status().isOk());
        postAs(lateLogin.token(), "/api/v1/driver/dispatches/" + d3 + "/start", null).andExpect(status().isOk());
        save("30-GET-dispatch-journey-partial-active-at-start", getAs(owner.token(), "/api/v1/dispatches/" + d3 + "/journey")
                .andExpect(status().isOk()));
        save("31-GET-reference-statuses", getAs(owner.token(), "/api/v1/reference/statuses").andExpect(status().isOk()));

        realMasterTrip();
    }

    /** The master trip report of a real dispatch, read directly through the service (no HTTP, read only). */
    private void realMasterTrip() throws Exception {
        String ref = System.getProperty("samples.realMasterTrip");
        if (ref == null || !ref.contains(":")) {
            return;
        }
        long tenantId = Long.parseLong(ref.split(":")[0]);
        long id = Long.parseLong(ref.split(":")[1]);
        TripReportService.Options options = new TripReportService.Options(20, 80, 0.8, true, true);
        Object report = masterTrips.detail(tenantId, id, options);
        ObjectNode envelope = json.createObjectNode().put("code", 200).put("msg", "Success");
        envelope.set("data", json.valueToTree(report));
        envelope.putNull("total");
        envelope.putNull("extend");
        write("40-GET-reports-master-trip-detail-REAL", envelope);
    }
}
