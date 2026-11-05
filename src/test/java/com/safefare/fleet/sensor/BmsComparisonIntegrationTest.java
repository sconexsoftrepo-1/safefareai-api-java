package com.safefare.fleet.sensor;

import com.fasterxml.jackson.databind.JsonNode;
import com.safefare.fleet.support.RbacTestSupport;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** BMS actual counts (GET /devices/{id}/bms) and the stop-wise comparison with sensor counts; JSON IR readings. */
class BmsComparisonIntegrationTest extends RbacTestSupport {

    private Session s;
    private long device;
    private Instant t;

    @BeforeEach
    void bus() throws Exception {
        s = session("ADMIN");
        device = device(s.tenantId());
        t = Instant.now().truncatedTo(ChronoUnit.MINUTES).minus(3, ChronoUnit.HOURS);
    }

    @Test
    void stopWiseComparisonOfSensorAndBmsCounts() throws Exception {
        long a = stop("Stop A", 12, t);
        long b = stop("Stop B", 18, t.plus(5, ChronoUnit.MINUTES));   // sensor says 18, BMS 17
        long c = stop("Stop C", null, t.plus(10, ChronoUnit.MINUTES)); // no valid IR reading
        stop("Stop D", 20, t.plus(15, ChronoUnit.MINUTES));             // no BMS row
        bms(a, 1, "Stop A", t, 12, 0, 12);
        bms(b, 2, "Stop B", t.plus(5, ChronoUnit.MINUTES), 6, 1, 17);
        bms(c, 3, "Stop C", t.plus(10, ChronoUnit.MINUTES), 4, 2, 19);
        ir(t, "{\"in\":12,\"out\":0,\"count\":12}");
        ir(t.plus(5, ChronoUnit.MINUTES), "{\"in\":7,\"out\":1,\"count\":18}");

        JsonNode r = body(get_(url("/stops/comparison"), s.token()).andExpect(status().isOk()));
        JsonNode stops = r.at("/data/stops");
        assertThat(stops.findValuesAsText("status")).containsExactly("MATCH", "MISMATCH", "NO_SENSOR_COUNT", "NO_BMS");

        assertThat(stops.at("/0/sensor/count").asInt()).isEqualTo(12);
        assertThat(stops.at("/0/sensor/boarded").asInt()).isEqualTo(12);
        assertThat(stops.at("/0/bms/passengerCount").asInt()).isEqualTo(12);
        assertThat(stops.at("/0/bms/stopSequence").asInt()).isEqualTo(1);

        assertThat(stops.at("/1/difference/count").asInt()).isEqualTo(1);    // 18 - 17
        assertThat(stops.at("/1/difference/boarded").asInt()).isEqualTo(1);  // 7 - 6
        assertThat(stops.at("/1/difference/alighted").asInt()).isZero();
        assertThat(stops.at("/2/difference/count").isNull()).isTrue();
        assertThat(stops.at("/3/bms").isNull()).isTrue();

        JsonNode sum = r.at("/data/summary");
        assertThat(sum.at("/visits").asInt()).isEqualTo(4);
        assertThat(sum.at("/visitsWithBms").asInt()).isEqualTo(3);
        assertThat(sum.at("/compared").asInt()).isEqualTo(2);
        assertThat(sum.at("/exactMatches").asInt()).isEqualTo(1);
        assertThat(sum.at("/matchRatePct").asDouble()).isEqualTo(50.0);
        assertThat(sum.at("/meanAbsoluteError").asDouble()).isEqualTo(0.5);
        assertThat(sum.at("/maxAbsoluteError").asInt()).isEqualTo(1);
        assertThat(sum.at("/bmsTotalBoarded").asLong()).isEqualTo(22);
        assertThat(sum.at("/sensorTotalBoarded").asLong()).isEqualTo(19);

        // Time filter: only the later visits.
        JsonNode later = body(get_(url("/stops/comparison?fromUtc=" + t.plus(4, ChronoUnit.MINUTES) + "&toUtc="
                + t.plus(1, ChronoUnit.HOURS)), s.token()));
        assertThat(later.at("/data/stops").findValuesAsText("stopName")).containsExactly("Stop B", "Stop C", "Stop D");
    }

    @Test
    void bmsRowsAreListedInVisitOrder() throws Exception {
        long a = stop("Stop A", 12, t);
        long b = stop("Stop B", 17, t.plus(5, ChronoUnit.MINUTES));
        bms(b, 2, "Stop B", t.plus(5, ChronoUnit.MINUTES), 6, 1, 17);
        bms(a, 1, "Stop A", t, 12, 0, 12);
        JsonNode r = body(get_(url("/bms"), s.token()).andExpect(status().isOk()));
        assertThat(r.at("/data/rows").findValuesAsText("stopName")).containsExactly("Stop A", "Stop B");
        assertThat(r.at("/data/rows/1/passengersBoarded").asInt()).isEqualTo(6);
        assertThat(r.at("/data/rows/1/passengerCount").asInt()).isEqualTo(17);
        assertThat(r.at("/data/rowCount").asInt()).isEqualTo(2);
    }

    @Test
    void otherTenantsAndMissingPermissionsAreRejected() throws Exception {
        Session other = session("ADMIN");
        long foreign = device(other.tenantId());
        get_("/api/v1/devices/" + foreign + "/bms", s.token()).andExpect(status().isNotFound());
        get_("/api/v1/devices/" + foreign + "/stops/comparison", s.token()).andExpect(status().isNotFound());
        Session nobody = sessionWith("OPERATOR", "device.read");
        get_("/api/v1/devices/" + device(nobody.tenantId()) + "/bms", nobody.token()).andExpect(status().isForbidden());
    }

    @Test
    void doorCounterJsonIrReadingsAreAcceptedAndCounted() throws Exception {
        Map<String, Object> r = reading("{ \"in\": 3, \"out\": 10, \"count\": 16 }");
        call("POST", "/api/v1/sensors/readings", s.token(), null, Map.of("readings", List.of(r)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.created").value(1));
        assertThat(jdbc.queryForObject("SELECT sensor_data FROM dbo.sensor WHERE device_id = ?", String.class, device))
                .isEqualTo("{\"in\":3,\"out\":10,\"count\":16}");
        // Same reading with other spacing is a retry, not a conflict.
        call("POST", "/api/v1/sensors/readings", s.token(), null,
                Map.of("readings", List.of(reading("{\"in\":3,\"out\":10,\"count\":16}"))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.duplicates").value(1));
        get_("/api/v1/devices/" + device + "/stops", s.token()).andExpect(jsonPath("$.data.latestOnboard.count").value(16));

        for (String bad : List.of("{\"in\":1,\"out\":2}", "{\"in\":-1,\"count\":3}", "{\"count\":2.5}", "[1,2]", "{bad")) {
            call("POST", "/api/v1/sensors/readings", s.token(), null, Map.of("readings", List.of(reading(bad))))
                    .andExpect(status().isBadRequest()).andExpect(jsonPath("$.extend.errorCode").value("INVALID_VALUE"));
        }
    }

    // ---- fixtures ------------------------------------------------------------------------------------------

    private String url(String path) {
        return "/api/v1/devices/" + device + path;
    }

    private long device(long tenantId) {
        Long group = jdbc.queryForObject("INSERT INTO dbo.device_groups (tenant_id, name) OUTPUT INSERTED.id VALUES (?, 'Buses')",
                Long.class, tenantId);
        String terminal = "BMS" + UUID.randomUUID().toString().replace("-", "").substring(0, 12).toUpperCase();
        return jdbc.queryForObject("""
                INSERT INTO dbo.devices (tenant_id, group_id, name, terminal_no, protocol_code) OUTPUT INSERTED.id
                VALUES (?, ?, 'Bus', ?, 1)""", Long.class, tenantId, group, terminal);
    }

    private long stop(String name, Integer count, Instant time) {
        return jdbc.queryForObject("""
                INSERT INTO dbo.stops (device_id, stop_name, lat, lon, count_of_people, stop_visit_time)
                OUTPUT INSERTED.stop_id VALUES (?, ?, 17.739000, 83.317500, ?, ?)""",
                Long.class, device, name, count, utc(time));
    }

    private void bms(long stopId, int seq, String name, Instant time, int boarded, int alighted, int onBoard) {
        jdbc.update("""
                INSERT INTO dbo.BMS (tenant_id, device_id, stop_id, stop_sequence, stop_name, lat, lon, stop_visit_time,
                                     passengers_boarded, passengers_alighted, passenger_count)
                VALUES (?, ?, ?, ?, ?, 17.739000, 83.317500, ?, ?, ?, ?)""",
                s.tenantId(), device, stopId, seq, name, utc(time), boarded, alighted, onBoard);
    }

    private void ir(Instant time, String data) {
        jdbc.update("""
                INSERT INTO dbo.sensor (sensor_id, sensor_sub_id, tenant_id, tenant_name, device_id, [timestamp], sensor_data)
                VALUES ('IR-01', 3, ?, 'IT', ?, ?, ?)""", s.tenantId(), device, utc(time), data);
    }

    private Map<String, Object> reading(String data) {
        Map<String, Object> r = new HashMap<>();
        r.put("sensorId", "IR-01");
        r.put("sensorSubId", 3);
        r.put("deviceId", device);
        r.put("timestamp", t.toString());
        r.put("sensorData", data);
        return r;
    }

    private static LocalDateTime utc(Instant time) {
        return LocalDateTime.ofInstant(time, ZoneOffset.UTC);
    }
}
