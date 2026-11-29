package com.safefare.fleet.sensor;

import com.fasterxml.jackson.databind.JsonNode;
import com.safefare.fleet.support.RbacTestSupport;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.ResultActions;

import java.sql.Timestamp;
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
import static org.hamcrest.Matchers.nullValue;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Sensor ingestion (POST /sensors/readings), stop-visit detection from stored GPS at bound geofences, and stop-wise
 * retrieval (GET /devices/{id}/stops). Runs in a rolled-back transaction against the real schema (needs V11).
 */
class SensorStopsIntegrationTest extends RbacTestSupport {

    private static final String READINGS = "/api/v1/sensors/readings";
    private static final double A_LAT = 17.385000;
    private static final double A_LON = 78.486700;
    private static final double B_LAT = 17.390000;
    private static final double B_LON = 78.490000;

    private Session s;
    private long device;
    /** A whole minute two hours ago: in the past, inside the default 24 h window. */
    private Instant t;

    @BeforeEach
    void bus() throws Exception {
        s = session("ADMIN");
        device = device(s.tenantId());
        t = Instant.now().truncatedTo(ChronoUnit.MINUTES).minus(2, ChronoUnit.HOURS);
    }

    // ---- ingestion and passenger counts --------------------------------------------------------------------

    @Test
    void irReadingsAtAStopGiveTheOnboardCountWhenTheBusLeft() throws Exception {
        stop(device, "Stop A", A_LAT, A_LON);
        visit(A_LAT, A_LON, t);

        JsonNode r = body(ingest(ir("IR-1", t.plusSeconds(20), "25"), ir("IR-1", t.plusSeconds(40), "28"))
                .andExpect(status().isOk()));
        assertThat(r.at("/data/created").asInt()).isEqualTo(2);
        assertThat(r.at("/data/stopVisitsUpdated").asInt()).isPositive();

        JsonNode stops = body(getStops(device, null, null).andExpect(status().isOk()));
        assertThat(stops.at("/data/countSemantics").asText()).isEqualTo("ONBOARD_SNAPSHOT");
        assertThat(stops.at("/data/stops")).hasSize(1);
        JsonNode v = stops.at("/data/stops/0");
        assertThat(v.at("/stopName").asText()).isEqualTo("Stop A");
        assertThat(v.at("/countOfPeople").asInt()).isEqualTo(28); // last reading at the stop, not 25 + 28
        assertThat(Instant.parse(v.at("/stopVisitTime").asText())).isEqualTo(t);
        assertThat(v.at("/lat").decimalValue()).isEqualByComparingTo("17.385000");
        assertThat(stops.at("/data/latestOnboard/count").asInt()).isEqualTo(28);
    }

    @Test
    void visitsToSeveralStopsAreKeptAsHistoryAndFilteredByTime() throws Exception {
        stop(device, "Stop A", A_LAT, A_LON);
        stop(device, "Stop B", B_LAT, B_LON);
        visit(A_LAT, A_LON, t);
        visit(B_LAT, B_LON, t.plus(10, ChronoUnit.MINUTES));
        ingest(ir("IR-1", t.plusSeconds(30), "25"), ir("IR-1", t.plus(10, ChronoUnit.MINUTES).plusSeconds(30), "30"))
                .andExpect(status().isOk());

        JsonNode all = body(getStops(device, t.minusSeconds(60), t.plus(1, ChronoUnit.HOURS)).andExpect(status().isOk()));
        assertThat(all.at("/data/stops").findValuesAsText("stopName")).containsExactly("Stop A", "Stop B");
        assertThat(all.at("/data/stops/0/countOfPeople").asInt()).isEqualTo(25);
        assertThat(all.at("/data/stops/1/countOfPeople").asInt()).isEqualTo(30);
        assertThat(all.at("/data/visitCount").asInt()).isEqualTo(2);

        JsonNode later = body(getStops(device, t.plus(5, ChronoUnit.MINUTES), t.plus(1, ChronoUnit.HOURS)));
        assertThat(later.at("/data/stops").findValuesAsText("stopName")).containsExactly("Stop B");

        getStops(device, t.plusSeconds(60), t).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.extend.errorCode").value("INVALID_VALUE"));
    }

    @Test
    void repeatedMessagesAreDuplicatesAndAConflictingValueIsRejected() throws Exception {
        stop(device, "Stop A", A_LAT, A_LON);
        visit(A_LAT, A_LON, t);
        Map<String, Object> reading = ir("IR-1", t.plusSeconds(20), "25");
        ingest(reading).andExpect(status().isOk()).andExpect(jsonPath("$.data.created").value(1));
        ingest(reading).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.created").value(0))
                .andExpect(jsonPath("$.data.duplicates").value(1))
                .andExpect(jsonPath("$.data.results[0].status").value("DUPLICATE"));
        // Same message twice in one batch, too.
        ingest(reading, reading).andExpect(status().isOk()).andExpect(jsonPath("$.data.duplicates").value(2));
        assertThat(count("SELECT COUNT(*) FROM dbo.sensor WHERE device_id = ?", device)).isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM dbo.stops WHERE device_id = ?", device)).isEqualTo(1);

        ingest(ir("IR-1", t.plusSeconds(20), "26")).andExpect(status().isConflict())
                .andExpect(jsonPath("$.extend.errorCode").value("DUPLICATE"));
    }

    @Test
    void repeatedGpsAndRepeatedProcessingDoNotDuplicateStopVisits() throws Exception {
        stop(device, "Stop A", A_LAT, A_LON);
        visit(A_LAT, A_LON, t);
        ingest(ir("IR-1", t.plusSeconds(20), "12")).andExpect(status().isOk());
        String url = "/api/v1/devices/" + device + "/stops/recalculate?fromUtc=" + t.minusSeconds(600) + "&toUtc=" + t.plusSeconds(600);
        call("POST", url, s.token(), null, null).andExpect(status().isOk());
        call("POST", url, s.token(), null, null).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.stopVisitsUpdated").value(0));
        assertThat(count("SELECT COUNT(*) FROM dbo.stops WHERE device_id = ?", device)).isEqualTo(1);
    }

    @Test
    void readingsArrivingOutOfOrderUseTheReadingTimeNotTheArrivalOrder() throws Exception {
        stop(device, "Stop A", A_LAT, A_LON);
        visit(A_LAT, A_LON, t);
        ingest(ir("IR-1", t.plusSeconds(40), "28")).andExpect(status().isOk());
        ingest(ir("IR-1", t.plusSeconds(20), "25")).andExpect(status().isOk()); // older, arrives later
        JsonNode stops = body(getStops(device, null, null));
        assertThat(stops.at("/data/stops")).hasSize(1);
        assertThat(stops.at("/data/stops/0/countOfPeople").asInt()).isEqualTo(28);
        assertThat(Instant.parse(stops.at("/data/stops/0/stopVisitTime").asText())).isEqualTo(t);
    }

    @Test
    void inactiveReadingsAreStoredButNeverCounted() throws Exception {
        stop(device, "Stop A", A_LAT, A_LON);
        visit(A_LAT, A_LON, t);
        Map<String, Object> inactive = ir("IR-1", t.plusSeconds(40), "99");
        inactive.put("activeStatus", false);
        ingest(ir("IR-1", t.plusSeconds(20), "25"), inactive).andExpect(status().isOk());
        assertThat(body(getStops(device, null, null)).at("/data/stops/0/countOfPeople").asInt()).isEqualTo(25);
    }

    @Test
    void aStopVisitWithoutAnyIrReadingHasNoCount() throws Exception {
        stop(device, "Stop A", A_LAT, A_LON);
        visit(A_LAT, A_LON, t);
        call("POST", "/api/v1/devices/" + device + "/stops/recalculate?fromUtc=" + t.minusSeconds(600) + "&toUtc="
                + t.plusSeconds(600), s.token(), null, null).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.stopVisitsUpdated").value(1));
        getStops(device, null, null).andExpect(jsonPath("$.data.stops[0].countOfPeople").value(nullValue()))
                .andExpect(jsonPath("$.data.latestOnboard").value(nullValue()));
    }

    @Test
    void withoutGpsTheReadingIsStoredButNoStopVisitIsInvented() throws Exception {
        stop(device, "Stop A", A_LAT, A_LON); // a stop exists, but no position was ever received
        ingest(ir("IR-1", t, "25")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.created").value(1))
                .andExpect(jsonPath("$.data.stopVisitsUpdated").value(0));
        assertThat(count("SELECT COUNT(*) FROM dbo.stops WHERE device_id = ?", device)).isZero();
        getStops(device, null, null).andExpect(jsonPath("$.data.latestOnboard.count").value(25));
    }

    @Test
    void positionsAwayFromEveryStopProduceNoVisit() throws Exception {
        stop(device, "Stop A", A_LAT, A_LON);
        visit(A_LAT + 0.01, A_LON, t); // parked 1.1 km away
        ingest(ir("IR-1", t.plusSeconds(20), "25")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.stopVisitsUpdated").value(0));
    }

    // ---- validation ----------------------------------------------------------------------------------------

    @Test
    void irReadingsMustBeWholeNumbersOfPeople() throws Exception {
        for (String bad : List.of("abc", "-3", "2.5", "100000", "OCCUPIED")) {
            ingest(ir("IR-1", t, bad)).andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.extend.errorCode").value("INVALID_VALUE"));
        }
        // All or nothing: one bad reading stores none of the batch.
        ingest(ir("IR-1", t, "25"), ir("IR-1", t.plusSeconds(1), "x")).andExpect(status().isBadRequest());
        assertThat(count("SELECT COUNT(*) FROM dbo.sensor WHERE device_id = ?", device)).isZero();
        // Leading zeros are normalized.
        ingest(ir("IR-1", t, "025")).andExpect(status().isOk());
        assertThat(jdbc.queryForObject("SELECT sensor_data FROM dbo.sensor WHERE device_id = ?", String.class, device))
                .isEqualTo("25");
    }

    @Test
    void textualReadingsAreAcceptedForTextualSensors() throws Exception {
        ingest(reading("SMOKE-1", 1, t, "SMOKE_DETECTED"), reading("SEAT-12", 4, t, "OCCUPIED"),
                reading("SEAT-13", 4, t, "EMPTY"), reading("US-1", 2, t, "120")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.created").value(4));
        JsonNode r = body(get_("/api/v1/devices/" + device + "/sensors/readings?sensorSubId=1", s.token())
                .andExpect(status().isOk()));
        assertThat(r.at("/data/0/sensorData").asText()).isEqualTo("SMOKE_DETECTED");
        assertThat(r.at("/data/0/numericValue").isNull()).isTrue();
        assertThat(r.at("/data/0/sensorName").asText()).isEqualTo("Smoke Sensor");
        assertThat(r.at("/data/0/tenantName").asText()).isEqualTo(s.tenant().getName());
        // Seat occupancy is never added to the IR count.
        assertThat(body(getStops(device, null, null)).at("/data/latestOnboard").isNull()).isTrue();
    }

    @Test
    void unknownSensorTypesAndDevicesAreRejected() throws Exception {
        ingest(reading("X-1", 99, t, "1")).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.extend.errorCode").value("INVALID_REFERENCE"));
        Map<String, Object> unknownDevice = ir("IR-1", t, "5");
        unknownDevice.put("deviceId", 999_999_999L);
        ingest(unknownDevice).andExpect(status().isNotFound());
        Map<String, Object> missing = ir("IR-1", t, "5");
        missing.remove("sensorId");
        ingest(missing).andExpect(status().isBadRequest());
    }

    @Test
    void timestampsAreStoredInUtcAndMustHaveAnOffset() throws Exception {
        Map<String, Object> ist = ir("IR-1", null, "7");
        ist.put("timestamp", "2026-11-02T14:30:00+05:30");
        ingest(ist).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.results[0].timestamp").value("2026-11-02T14:30:00+05:30"));
        Timestamp stored = jdbc.queryForObject("SELECT [timestamp] FROM dbo.sensor WHERE device_id = ?", Timestamp.class, device);
        assertThat(stored.toLocalDateTime()).isEqualTo(LocalDateTime.of(2026, 11, 2, 9, 0));

        Map<String, Object> local = ir("IR-1", null, "7");
        local.put("timestamp", "2026-11-02T14:30:00");
        ingest(local).andExpect(status().isBadRequest());
        ingest(ir("IR-1", Instant.now().plus(1, ChronoUnit.HOURS), "7")).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.extend.errorCode").value("INVALID_VALUE"));
    }

    // ---- tenant authorization ------------------------------------------------------------------------------

    @Test
    void tenantsAreIsolated() throws Exception {
        Session other = session("ADMIN");
        long otherDevice = device(other.tenantId());

        Map<String, Object> foreign = ir("IR-1", t, "5");
        foreign.put("deviceId", otherDevice);
        ingest(foreign).andExpect(status().isNotFound());

        Map<String, Object> wrongTenant = ir("IR-1", t, "5");
        wrongTenant.put("tenantId", other.tenantId());
        ingest(wrongTenant).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.extend.errorCode").value("TENANT_ACCESS_DENIED"));

        getStops(otherDevice, null, null).andExpect(status().isNotFound());
        get_("/api/v1/devices/" + otherDevice + "/sensors/readings", s.token()).andExpect(status().isNotFound());
        assertThat(count("SELECT COUNT(*) FROM dbo.sensor WHERE device_id = ?", otherDevice)).isZero();
    }

    @Test
    void permissionsAreRequired() throws Exception {
        Session reader = sessionWith("OPERATOR", "sensor.read");
        long own = device(reader.tenantId());
        Map<String, Object> r = ir("IR-1", t, "5");
        r.put("deviceId", own);
        call("POST", READINGS, reader.token(), null, Map.of("readings", List.of(r))).andExpect(status().isForbidden());
        get_("/api/v1/devices/" + own + "/stops", reader.token()).andExpect(status().isOk());

        Session nobody = sessionWith("OPERATOR", "device.read");
        get_("/api/v1/devices/" + device(nobody.tenantId()) + "/stops", nobody.token()).andExpect(status().isForbidden());
    }

    @Test
    void safeFareAdminMustChooseTheTenant() throws Exception {
        PlatformSession p = platform();
        call("POST", READINGS, p.token(), null, Map.of("readings", List.of(ir("IR-1", t, "5"))))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.extend.errorCode").value("TENANT_REQUIRED"));
        call("POST", READINGS, p.token(), s.tenantId(), Map.of("readings", List.of(ir("IR-1", t, "5"))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.created").value(1));
        get_("/api/v1/devices/" + device + "/stops", p.token()).andExpect(status().isOk());
    }

    @Test
    void sensorTypesAreSeeded() throws Exception {
        JsonNode types = body(get_("/api/v1/sensors/types", s.token()).andExpect(status().isOk()));
        assertThat(types.at("/data").findValuesAsText("sensorName"))
                .containsExactly("Smoke Sensor", "Ultrasonic Sensor", "IR Sensor", "Pressure Sensor", "Alcohol Sensor");
    }

    // ---- fixtures ------------------------------------------------------------------------------------------

    private long device(long tenantId) {
        Long group = jdbc.queryForObject("INSERT INTO dbo.device_groups (tenant_id, name) OUTPUT INSERTED.id VALUES (?, 'Buses')",
                Long.class, tenantId);
        String terminal = "BUS" + UUID.randomUUID().toString().replace("-", "").substring(0, 12).toUpperCase();
        return jdbc.queryForObject("""
                INSERT INTO dbo.devices (tenant_id, group_id, name, terminal_no, protocol_code) OUTPUT INSERTED.id
                VALUES (?, ?, 'Bus', ?, 1)""", Long.class, tenantId, group, terminal);
    }

    /** A POINT geofence bound to the bus: a stop. */
    private void stop(long deviceId, String name, double lat, double lon) {
        Long fence = jdbc.queryForObject("""
                INSERT INTO dbo.geofences (tenant_id, name, shape_type) OUTPUT INSERTED.id
                SELECT tenant_id, ?, 'POINT' FROM dbo.devices WHERE id = ?""", Long.class, name, deviceId);
        jdbc.update("INSERT INTO dbo.geofence_points (geofence_id, seq, lon, lat) VALUES (?, 1, ?, ?)", fence, lon, lat);
        jdbc.update("INSERT INTO dbo.geofence_bindings (geofence_id, target_type, target_id) VALUES (?, 'DEVICE', ?)",
                fence, deviceId);
    }

    /** Approach from 330 m south, stop for 60 s (4 positions), drive on to 330 m north. */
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
                SELECT tenant_id, id, ?, ?, ?, ? FROM dbo.devices WHERE id = ?""",
                LocalDateTime.ofInstant(time, ZoneOffset.UTC), lat, lon, speed, device);
    }

    private Map<String, Object> ir(String sensorId, Instant time, String value) {
        return reading(sensorId, 3, time, value);
    }

    private Map<String, Object> reading(String sensorId, int subId, Instant time, String value) {
        Map<String, Object> r = new HashMap<>();
        r.put("sensorId", sensorId);
        r.put("sensorSubId", subId);
        r.put("deviceId", device);
        if (time != null) {
            r.put("timestamp", time.toString());
        }
        r.put("sensorData", value);
        return r;
    }

    @SafeVarargs
    private ResultActions ingest(Map<String, Object>... readings) throws Exception {
        return call("POST", READINGS, s.token(), null, Map.of("readings", new ArrayList<>(List.of(readings))));
    }

    private ResultActions getStops(long deviceId, Instant from, Instant to) throws Exception {
        String url = "/api/v1/devices/" + deviceId + "/stops";
        if (from != null) {
            url += "?fromUtc=" + from + "&toUtc=" + to;
        }
        return get_(url, s.token());
    }
}
