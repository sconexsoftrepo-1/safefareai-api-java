package com.safefare.fleet.sensor;

import com.fasterxml.jackson.databind.JsonNode;
import com.safefare.fleet.support.RbacTestSupport;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.ResultActions;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * BMS vs IR sensor passenger counts through the APIs: stop-wise counts, comparison, passenger summary, capacity
 * monitoring and alerts, duplicate / late readings and recalculation.
 */
class PassengerCountIntegrationTest extends RbacTestSupport {

    private Session s;
    private long device;
    private Instant t;

    @BeforeEach
    void bus() throws Exception {
        s = session("ADMIN");
        device = device(s.tenantId());
        t = Instant.now().truncatedTo(ChronoUnit.MINUTES).minus(3, ChronoUnit.HOURS);
    }

    private Instant at(int minutes) {
        return t.plus(minutes, ChronoUnit.MINUTES);
    }

    // ---- stop-wise counts --------------------------------------------------------------------------------

    @Test
    void stopsReturnIndependentBmsAndSensorCountsPerStop() throws Exception {
        trip(new int[][] {{12, 0, 12, 0}, {5, 0, 7, 0}, {3, 0, 2, 0}, {4, 0, 4, 0}});

        JsonNode stops = body(get_(url("/stops"), s.token()).andExpect(status().isOk())).at("/data/stops");
        assertThat(stops.findValuesAsText("actualCount")).containsExactly("12", "17", "20", "24");
        assertThat(stops.findValuesAsText("sensorCount")).containsExactly("12", "19", "21", "25");
        assertThat(stops.findValuesAsText("difference")).containsExactly("0", "2", "1", "1");
        assertThat(stops.findValuesAsText("comparisonStatus")).containsExactly("MATCH", "MISMATCH", "MISMATCH", "MISMATCH");
        JsonNode second = stops.get(1);
        assertThat(second.at("/bmsBoarded").asInt()).isEqualTo(5);
        assertThat(second.at("/bmsAlighted").asInt()).isZero();
        assertThat(second.at("/sensorBoarded").asInt()).isEqualTo(7);
        assertThat(second.at("/sensorAlighted").asInt()).isZero();
        assertThat(second.at("/busCapacity").asInt()).isEqualTo(44);
        assertThat(second.at("/actualOverCapacity").asBoolean()).isFalse();
        assertThat(second.at("/sensorOverCapacityBy").asInt()).isZero();
        assertThat(second.at("/tripStartStopId").asLong()).isEqualTo(stops.get(0).at("/stopId").asLong());
        assertThat(second.at("/stopName").asText()).isEqualTo("Stop 2");
        assertThat(Instant.parse(second.at("/stopVisitTime").asText())).isEqualTo(at(5));
    }

    @Test
    void aWindowStartingMidTripStillCarriesTheTripCountsForward() throws Exception {
        trip(new int[][] {{12, 0, 12, 0}, {5, 0, 7, 0}, {3, 0, 2, 0}});
        JsonNode stops = body(get_(url("/stops?fromUtc=" + at(4) + "&toUtc=" + at(60)), s.token())).at("/data/stops");
        assertThat(stops.findValuesAsText("stopName")).containsExactly("Stop 2", "Stop 3");
        assertThat(stops.findValuesAsText("actualCount")).containsExactly("17", "20");
        assertThat(stops.findValuesAsText("sensorCount")).containsExactly("19", "21");
    }

    // ---- comparison ------------------------------------------------------------------------------------------

    @Test
    void test4OverCapacityIsKeptUncappedFlaggedAndAlertedOnce() throws Exception {
        long[] ids = trip(new int[][] {{42, 0, 42, 0}, {5, 0, 7, 0}});
        JsonNode r = body(get_(url("/stops/comparison"), s.token()).andExpect(status().isOk())).at("/data");
        JsonNode stop = r.at("/stops/1");
        assertThat(stop.at("/bms/actualCount").asInt()).isEqualTo(47);
        assertThat(stop.at("/sensor/sensorCount").asInt()).isEqualTo(49);
        assertThat(stop.at("/difference/count").asInt()).isEqualTo(2);
        assertThat(stop.at("/comparisonStatus").asText()).isEqualTo("OVER_CAPACITY_MISMATCH");
        assertThat(stop.at("/status").asText()).isEqualTo("OVER_CAPACITY_MISMATCH");
        assertThat(stop.at("/capacity/busCapacity").asInt()).isEqualTo(44);
        assertThat(stop.at("/capacity/capacitySource").asText()).isEqualTo("DEFAULT");
        assertThat(stop.at("/capacity/actualOverCapacity").asBoolean()).isTrue();
        assertThat(stop.at("/capacity/sensorOverCapacity").asBoolean()).isTrue();
        assertThat(stop.at("/capacity/actualOverCapacityBy").asInt()).isEqualTo(3);
        assertThat(stop.at("/capacity/sensorOverCapacityBy").asInt()).isEqualTo(5);
        assertThat(r.at("/summary/overCapacityStops").asInt()).isEqualTo(1);

        // Original data is untouched.
        assertThat(jdbc.queryForObject("SELECT passenger_count FROM dbo.BMS WHERE stop_id = ?", Integer.class, ids[1]))
                .isEqualTo(47);

        String recalc = url("/stops/recalculate?fromUtc=" + at(-10) + "&toUtc=" + at(60));
        JsonNode first = body(call("POST", recalc, s.token(), null, null).andExpect(status().isOk()));
        assertThat(first.at("/data/passengerAlerts").asInt()).isEqualTo(3); // actual + sensor capacity, mismatch
        assertThat(alerts(ids[1])).containsExactlyInAnyOrder("ACTUAL_OVER_CAPACITY", "SENSOR_OVER_CAPACITY", "SENSOR_MISMATCH");
        assertThat(count("""
                SELECT COUNT(*) FROM dbo.passenger_alerts
                WHERE stop_id = ? AND alert_type = 'SENSOR_OVER_CAPACITY' AND sensor_count = 49 AND over_capacity_by = 5
                  AND bus_capacity = 44 AND notified = 1""", ids[1])).isEqualTo(1);
        long notes = count("SELECT COUNT(*) FROM dbo.notifications WHERE tenant_id = ? AND type = 'SENSOR' AND ref_id = ?",
                s.tenantId(), String.valueOf(device));
        assertThat(notes).isEqualTo(3);

        body(call("POST", recalc, s.token(), null, null).andExpect(jsonPath("$.data.passengerAlerts").value(0)));
        assertThat(count("SELECT COUNT(*) FROM dbo.notifications WHERE tenant_id = ? AND type = 'SENSOR' AND ref_id = ?",
                s.tenantId(), String.valueOf(device))).isEqualTo(notes);
    }

    @Test
    void test6And7MissingDataIsNeverReportedAsMatch() throws Exception {
        long a = stop("Stop A", at(0));
        long b = stop("Stop B", at(5));   // BMS, no IR reading
        long c = stop("Stop C", at(10));  // IR, no BMS
        bms(a, 1, at(0), 12, 0, 12);
        bms(b, 2, at(5), 5, 0, 17);
        ir(at(0), 12, 0, 12);
        ir(at(10), 3, 0, 15);

        JsonNode stops = body(get_(url("/stops/comparison"), s.token())).at("/data/stops");
        assertThat(stops.findValuesAsText("comparisonStatus")).containsExactly("MATCH", "NO_SENSOR_COUNT", "NO_BMS");
        assertThat(stops.at("/1/bms/actualCount").asInt()).isEqualTo(17);
        assertThat(stops.at("/1/sensor/sensorCount").isNull()).isTrue();
        assertThat(stops.at("/1/notes").toString()).contains("SENSOR_READINGS_MISSING");
        assertThat(stops.at("/2/bms").isNull()).isTrue();
        assertThat(stops.at("/2/notes").toString()).contains("BMS_MISSING");
    }

    @Test
    void test8DuplicateIngestionIsNotCountedTwice() throws Exception {
        long a = stop("Stop A", at(0));
        long b = stop("Stop B", at(5));
        bms(a, 1, at(0), 12, 0, 12);
        bms(b, 2, at(5), 5, 0, 17);
        ir(at(0), 12, 0, 12);
        Map<String, Object> reading = reading(at(5).plusSeconds(10), "{\"in\":5,\"out\":0,\"count\":17}");

        ingest(reading).andExpect(status().isOk()).andExpect(jsonPath("$.data.created").value(1));
        ingest(reading).andExpect(status().isOk()).andExpect(jsonPath("$.data.duplicates").value(1));

        JsonNode stop = body(get_(url("/stops/comparison"), s.token())).at("/data/stops/1");
        assertThat(stop.at("/sensor/sensorCount").asInt()).isEqualTo(17);
        assertThat(stop.at("/sensor/readings").asInt()).isEqualTo(1);
        assertThat(stop.at("/comparisonStatus").asText()).isEqualTo("MATCH");
    }

    @Test
    void lateReadingsAreReconciledAndIngestRecordsTheirAlerts() throws Exception {
        long a = stop("Stop A", at(0));
        long b = stop("Stop B", at(5));
        bms(a, 1, at(0), 40, 0, 40);
        bms(b, 2, at(5), 2, 0, 42);
        ir(at(0), 40, 0, 40);
        get_(url("/stops/comparison"), s.token()).andExpect(jsonPath("$.data.stops[1].comparisonStatus").value("NO_SENSOR_COUNT"));

        // The reading for Stop B arrives late (and puts the sensor count over capacity).
        JsonNode r = body(ingest(reading(at(5).plusSeconds(30), "{\"in\":6,\"out\":0,\"count\":46}"))
                .andExpect(status().isOk()));
        assertThat(r.at("/data/passengerAlerts").asInt()).isEqualTo(2); // sensor over capacity + mismatch
        JsonNode stop = body(get_(url("/stops/comparison"), s.token())).at("/data/stops/1");
        assertThat(stop.at("/sensor/sensorCount").asInt()).isEqualTo(46);
        assertThat(stop.at("/comparisonStatus").asText()).isEqualTo("OVER_CAPACITY_MISMATCH");
        assertThat(stop.at("/capacity/actualOverCapacity").asBoolean()).isFalse();
        assertThat(alerts(b)).containsExactlyInAnyOrder("SENSOR_OVER_CAPACITY", "SENSOR_MISMATCH");
    }

    @Test
    void aMismatchIsRaisedOnTheAlertsScreenAndNotifiedButIsNotASafetyEvent() throws Exception {
        long a = stop("Stop A", at(0));
        long b = stop("Stop B", at(5));
        bms(a, 1, at(0), 12, 0, 12);
        bms(b, 2, at(5), 9, 3, 18);
        ir(at(0), 12, 0, 12);

        // The IR sensor at Stop B disagrees with BMS: sensor 23, BMS 18.
        JsonNode r = body(ingest(reading(at(5).plusSeconds(30), "{\"in\":14,\"out\":3,\"count\":23}"))
                .andExpect(status().isOk()));
        assertThat(r.at("/data/passengerAlerts").asInt()).isEqualTo(1);
        assertThat(alerts(b)).containsExactly("SENSOR_MISMATCH");

        // Alerts screen.
        String window = "from=" + at(-60) + "&to=" + at(60) + "&deviceIds=" + device;
        JsonNode list = body(get_("/api/v1/alerts?" + window, s.token()).andExpect(status().isOk()));
        assertThat(list.at("/data")).hasSize(1);
        JsonNode alert = list.at("/data/0");
        long alarmId = alert.at("/id").asLong();
        assertThat(alert.at("/vendorAlarmId").asText()).isEqualTo("PAX-MISMATCH-" + b);
        assertThat(alert.at("/alarmTypeId").asInt()).isEqualTo(100001);
        assertThat(alert.at("/alarmName").asText()).isEqualTo("Passenger Count Mismatch");
        assertThat(alert.at("/kind").asText()).isEqualTo("ROUTINE");
        assertThat(alert.at("/severity").asInt()).isEqualTo(3);
        assertThat(Instant.parse(alert.at("/alarmTime").asText())).isEqualTo(at(5));
        assertThat(alert.at("/handlingStatus").asText()).isEqualTo("NEW");
        assertThat(alert.at("/mediaStatus").asText()).isEqualTo("NONE");
        assertThat(alert.at("/address").asText()).isEqualTo("Stop B: sensor 23, BMS 18 (difference +5)");
        assertThat(alert.at("/lat").asDouble()).isEqualTo(17.739);
        // ... and it can be handled like any alert.
        call("POST", "/api/v1/alerts/" + alarmId + "/acknowledge", s.token(), null, Map.of())
                .andExpect(status().isOk());
        get_("/api/v1/alerts/" + alarmId, s.token()).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.alert.handlingStatus").value("ACKNOWLEDGED"));

        // Notification to the tenant ADMIN, linked to the alert.
        JsonNode notes = body(get_("/api/v1/notifications?type=SENSOR", s.token()).andExpect(status().isOk()));
        List<JsonNode> mismatches = new ArrayList<>();
        notes.at("/data").forEach(n -> {
            if ("PASSENGER_COUNT_MISMATCH".equals(n.at("/details/kind").asText())) {
                mismatches.add(n);
            }
        });
        assertThat(mismatches).hasSize(1);
        JsonNode note = mismatches.get(0);
        assertThat(note.at("/severity").asInt()).isEqualTo(3);
        assertThat(note.at("/title").asText()).isEqualTo("Bus passenger count mismatch: sensor 23, BMS 18");
        assertThat(note.at("/details/kind").asText()).isEqualTo("PASSENGER_COUNT_MISMATCH");
        assertThat(note.at("/details/alarmId").asLong()).isEqualTo(alarmId);
        assertThat(note.at("/details/difference").asInt()).isEqualTo(5);

        // Re-processing the same data raises nothing new.
        call("POST", url("/stops/recalculate?fromUtc=" + at(-10) + "&toUtc=" + at(30)), s.token(), null, null)
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.passengerAlerts").value(0));
        assertThat(count("SELECT COUNT(*) FROM dbo.alarms WHERE device_id = ?", device)).isEqualTo(1);
        assertThat(count("""
                SELECT COUNT(*) FROM dbo.notifications
                WHERE tenant_id = ? AND type = 'SENSOR' AND payload LIKE '%PASSENGER_COUNT_MISMATCH%'""", s.tenantId()))
                .isEqualTo(1);

        // Not a driving-safety event: no safety analytics, no penalty in the vehicle score.
        String range = "from=" + at(-60) + "&to=" + at(60);
        get_("/api/v1/safety/analytics?" + range, s.token()).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.totals.total").value(0));
        JsonNode scores = body(get_("/api/v1/safety/scores/vehicles?" + range, s.token()).andExpect(status().isOk()));
        JsonNode bus = null;
        for (JsonNode v : scores.at("/data")) {
            if (v.at("/id").asLong() == device) {
                bus = v;
            }
        }
        assertThat(bus).isNotNull();
        assertThat(bus.at("/alarmCount").asInt()).isZero();
        assertThat(bus.at("/penaltyPoints").asInt()).isZero();
        assertThat(bus.at("/score").decimalValue()).isEqualByComparingTo("100");
    }

    @Test
    void readingsAboveCapacityAreAcceptedAndStoredUnchanged() throws Exception {
        ingest(reading(at(0), "{\"in\":60,\"out\":0,\"count\":60}")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.created").value(1));
        assertThat(jdbc.queryForObject("SELECT sensor_data FROM dbo.sensor WHERE device_id = ?", String.class, device))
                .isEqualTo("{\"in\":60,\"out\":0,\"count\":60}");
    }

    // ---- capacity per vehicle -------------------------------------------------------------------------------

    @Test
    void theFittedVehiclesCapacityReplacesTheDefault() throws Exception {
        long vehicle = body(call("POST", "/api/v1/vehicles", s.token(), null,
                Map.of("vehicleNumber", "AP29Z" + device, "passengerCapacity", 50)).andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.passengerCapacity").value(50))).at("/data/id").asLong();
        jdbc.update("UPDATE dbo.devices SET vehicle_id = ? WHERE id = ?", vehicle, device);
        trip(new int[][] {{42, 0, 42, 0}, {5, 0, 7, 0}});

        JsonNode stop = body(get_(url("/stops"), s.token())).at("/data");
        assertThat(stop.at("/busCapacity").asInt()).isEqualTo(50);
        assertThat(stop.at("/capacitySource").asText()).isEqualTo("VEHICLE");
        assertThat(stop.at("/stops/1/actualOverCapacity").asBoolean()).isFalse(); // 47 <= 50
        assertThat(stop.at("/stops/1/comparisonStatus").asText()).isEqualTo("MISMATCH");

        call("POST", "/api/v1/vehicles", s.token(), null, Map.of("vehicleNumber", "X1", "passengerCapacity", 0))
                .andExpect(status().isBadRequest());
    }

    // ---- passenger summary -----------------------------------------------------------------------------------

    @Test
    void passengerSummaryForTheDashboard() throws Exception {
        long[] ids = trip(new int[][] {{12, 0, 12, 0}, {5, 0, 7, 0}, {30, 0, 30, 0}, {0, 10, 0, 12}});
        long extra = stop("Stop 5", at(20)); // no BMS, no IR
        assertThat(ids).hasSize(4);
        assertThat(extra).isPositive();

        JsonNode d = body(get_(url("/passenger-summary"), s.token()).andExpect(status().isOk())).at("/data");
        assertThat(d.at("/deviceId").asLong()).isEqualTo(device);
        assertThat(d.at("/busCapacity").asInt()).isEqualTo(44);
        assertThat(d.at("/totalStops").asInt()).isEqualTo(5);
        // actual 12, 17, 47, 37 / sensor 12, 19, 49, 37 / stop 5: neither
        assertThat(d.at("/comparedStops").asInt()).isEqualTo(4);
        assertThat(d.at("/matchedStops").asInt()).isEqualTo(2);
        assertThat(d.at("/mismatchedStops").asInt()).isEqualTo(2);
        assertThat(d.at("/overCapacityStops").asInt()).isEqualTo(1);  // 47/49 at stop 3
        assertThat(d.at("/missingBmsStops").asInt()).isEqualTo(1);
        assertThat(d.at("/missingSensorStops").asInt()).isEqualTo(1);
        assertThat(d.at("/matchRatePct").asDouble()).isEqualTo(50.0);
        assertThat(d.at("/maximumActualPassengerCount").asInt()).isEqualTo(47);
        assertThat(d.at("/maximumSensorPassengerCount").asInt()).isEqualTo(49);
        assertThat(d.at("/latestActualCount").asInt()).isEqualTo(37);
        assertThat(d.at("/latestSensorCount").asInt()).isEqualTo(37);
        assertThat(d.at("/latestDifference").asInt()).isZero();
        assertThat(d.at("/actualOverCapacity").asBoolean()).isFalse();
        assertThat(Instant.parse(d.at("/lastUpdatedAt").asText())).isEqualTo(at(20));

        JsonNode window = body(get_(url("/passenger-summary?fromUtc=" + at(9) + "&toUtc=" + at(12)), s.token())).at("/data");
        assertThat(window.at("/totalStops").asInt()).isEqualTo(1);
        assertThat(window.at("/actualOverCapacity").asBoolean()).isTrue();
        assertThat(window.at("/actualOverCapacityBy").asInt()).isEqualTo(3);
        assertThat(window.at("/sensorOverCapacityBy").asInt()).isEqualTo(5);
    }

    @Test
    void passengerSummaryIsTenantIsolatedAndNeedsSensorRead() throws Exception {
        Session other = session("ADMIN");
        get_("/api/v1/devices/" + device(other.tenantId()) + "/passenger-summary", s.token()).andExpect(status().isNotFound());
        Session nobody = sessionWith("OPERATOR", "device.read");
        get_("/api/v1/devices/" + device(nobody.tenantId()) + "/passenger-summary", nobody.token())
                .andExpect(status().isForbidden());
        Session reader = sessionWith("OPERATOR", "sensor.read");
        get_("/api/v1/devices/" + device(reader.tenantId()) + "/passenger-summary", reader.token())
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.totalStops").value(0))
                .andExpect(jsonPath("$.data.matchRatePct").doesNotExist());
    }

    // ---- recalculation (GPS -> visits) -------------------------------------------------------------------------

    @Test
    void test10RecalculatingTwiceCreatesNoDuplicateVisitsAndTheSameCounts() throws Exception {
        geofence("Stop A", 17.385, 78.4867);
        geofence("Stop B", 17.395, 78.4867);
        visit(17.385, 78.4867, at(0));
        visit(17.395, 78.4867, at(5));
        ingest(reading(at(0).plusSeconds(20), "{\"in\":12,\"out\":0,\"count\":12}"),
                reading(at(5).plusSeconds(20), "{\"in\":7,\"out\":0,\"count\":19}")).andExpect(status().isOk());
        List<Long> visits = jdbc.queryForList("SELECT stop_id FROM dbo.stops WHERE device_id = ? ORDER BY stop_visit_time",
                Long.class, device);
        assertThat(visits).hasSize(2);
        bms(visits.get(0), 1, at(0), 12, 0, 12);
        bms(visits.get(1), 2, at(5), 5, 0, 17);

        String recalc = url("/stops/recalculate?fromUtc=" + at(-10) + "&toUtc=" + at(30));
        call("POST", recalc, s.token(), null, null).andExpect(status().isOk());
        String before = body(get_(url("/stops"), s.token())).at("/data/stops").toString();
        call("POST", recalc, s.token(), null, null).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.stopVisitsUpdated").value(0))
                .andExpect(jsonPath("$.data.passengerAlerts").value(0));
        JsonNode after = body(get_(url("/stops"), s.token())).at("/data/stops");
        assertThat(after.toString()).isEqualTo(before);
        assertThat(count("SELECT COUNT(*) FROM dbo.stops WHERE device_id = ?", device)).isEqualTo(2);
        assertThat(after.findValuesAsText("actualCount")).containsExactly("12", "17");
        assertThat(after.findValuesAsText("sensorCount")).containsExactly("12", "19");
    }

    @Test
    void swaggerDocumentsTheNewEndpointAndFields() throws Exception {
        JsonNode doc = body(mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                .get("/v3/api-docs")).andExpect(status().isOk()));
        assertThat(doc.at("/paths/~1api~1v1~1devices~1{id}~1passenger-summary/get").isMissingNode()).isFalse();
        JsonNode schemas = doc.at("/components/schemas");
        assertThat(schemas.at("/PassengerSummaryDto/properties").has("matchRatePct")).isTrue();
        assertThat(schemas.at("/StopVisitDto/properties").has("sensorCount")).isTrue();
        assertThat(schemas.at("/StopVisitDto/properties/comparisonStatus/enum").toString())
                .contains("OVER_CAPACITY_MISMATCH", "NO_SENSOR_COUNT");
        assertThat(schemas.at("/CapacityDto/properties").has("sensorOverCapacityBy")).isTrue();
        assertThat(schemas.at("/VehicleRequest/properties").has("passengerCapacity")).isTrue();
    }

    // ---- fixtures --------------------------------------------------------------------------------------------

    private String url(String path) {
        return "/api/v1/devices/" + device + path;
    }

    /** One stop per row {bmsIn, bmsOut, irIn, irOut}, 5 minutes apart, BMS sequence 1..n. @return stop ids */
    private long[] trip(int[][] stops) {
        long[] ids = new long[stops.length];
        int onBoard = 0;
        int sensor = 0;
        for (int i = 0; i < stops.length; i++) {
            Instant time = at(5 * i);
            ids[i] = stop("Stop " + (i + 1), time);
            onBoard += stops[i][0] - stops[i][1];
            sensor += stops[i][2] - stops[i][3];
            bms(ids[i], i + 1, time, stops[i][0], stops[i][1], onBoard);
            ir(time.plusSeconds(10), stops[i][2], stops[i][3], sensor);
        }
        return ids;
    }

    private List<String> alerts(long stopId) {
        return jdbc.queryForList("SELECT alert_type FROM dbo.passenger_alerts WHERE stop_id = ?", String.class, stopId);
    }

    private long device(long tenantId) {
        Long group = jdbc.queryForObject("INSERT INTO dbo.device_groups (tenant_id, name) OUTPUT INSERTED.id VALUES (?, 'Buses')",
                Long.class, tenantId);
        String terminal = "PAX" + UUID.randomUUID().toString().replace("-", "").substring(0, 12).toUpperCase();
        return jdbc.queryForObject("""
                INSERT INTO dbo.devices (tenant_id, group_id, name, terminal_no, protocol_code) OUTPUT INSERTED.id
                VALUES (?, ?, 'Bus', ?, 1)""", Long.class, tenantId, group, terminal);
    }

    private long stop(String name, Instant time) {
        return jdbc.queryForObject("""
                INSERT INTO dbo.stops (device_id, stop_name, lat, lon, count_of_people, stop_visit_time)
                OUTPUT INSERTED.stop_id VALUES (?, ?, 17.739000, 83.317500, NULL, ?)""", Long.class, device, name, utc(time));
    }

    private void bms(long stopId, int seq, Instant time, int boarded, int alighted, int onBoard) {
        jdbc.update("""
                INSERT INTO dbo.BMS (tenant_id, device_id, stop_id, stop_sequence, stop_name, lat, lon, stop_visit_time,
                                     passengers_boarded, passengers_alighted, passenger_count)
                VALUES (?, ?, ?, ?, 'BMS stop', 17.739000, 83.317500, ?, ?, ?, ?)""",
                s.tenantId(), device, stopId, seq, utc(time), boarded, alighted, onBoard);
    }

    private void ir(Instant time, int in, int out, int count) {
        jdbc.update("""
                INSERT INTO dbo.sensor (sensor_id, sensor_sub_id, tenant_id, tenant_name, device_id, [timestamp], sensor_data)
                VALUES ('IR-01', 3, ?, 'IT', ?, ?, ?)""", s.tenantId(), device, utc(time),
                "{\"in\":" + in + ",\"out\":" + out + ",\"count\":" + count + "}");
    }

    private Map<String, Object> reading(Instant time, String data) {
        Map<String, Object> r = new HashMap<>();
        r.put("sensorId", "IR-01");
        r.put("sensorSubId", 3);
        r.put("deviceId", device);
        r.put("timestamp", time.toString());
        r.put("sensorData", data);
        return r;
    }

    @SafeVarargs
    private ResultActions ingest(Map<String, Object>... readings) throws Exception {
        return call("POST", "/api/v1/sensors/readings", s.token(), null, Map.of("readings", new ArrayList<>(List.of(readings))));
    }

    /** A POINT geofence bound to the bus: a stop. */
    private void geofence(String name, double lat, double lon) {
        Long fence = jdbc.queryForObject("""
                INSERT INTO dbo.geofences (tenant_id, name, shape_type) OUTPUT INSERTED.id
                SELECT tenant_id, ?, 'POINT' FROM dbo.devices WHERE id = ?""", Long.class, name, device);
        jdbc.update("INSERT INTO dbo.geofence_points (geofence_id, seq, lon, lat) VALUES (?, 1, ?, ?)", fence, lon, lat);
        jdbc.update("INSERT INTO dbo.geofence_bindings (geofence_id, target_type, target_id) VALUES (?, 'DEVICE', ?)",
                fence, device);
    }

    /** Approach from 330 m south, stop for 60 s, drive on to 330 m north. */
    private void visit(double lat, double lon, Instant arrival) {
        position(arrival.minusSeconds(15), lat - 0.003, lon, 40f);
        for (int i = 0; i <= 60; i += 20) {
            position(arrival.plusSeconds(i), lat, lon, 0f);
        }
        position(arrival.plusSeconds(75), lat + 0.003, lon, 35f);
    }

    private void position(Instant time, double lat, double lon, float speed) {
        jdbc.update("""
                INSERT INTO dbo.device_positions (tenant_id, device_id, device_time, lat, lon, speed_kmh)
                SELECT tenant_id, id, ?, ?, ?, ? FROM dbo.devices WHERE id = ?""", utc(time), lat, lon, speed, device);
    }

    private static LocalDateTime utc(Instant time) {
        return LocalDateTime.ofInstant(time, ZoneOffset.UTC);
    }
}
