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
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * GET /api/v1/devices/{deviceId}/sensors/alcohol against the real schema, in a rolled-back transaction. Readings are
 * inserted directly into dbo.sensor so that values the ingestion API would reject (empty) can be tested too.
 */
class AlcoholDetectionIntegrationTest extends RbacTestSupport {

    private Session s;
    private long device;
    /** A whole minute two hours ago. */
    private Instant t;

    @BeforeEach
    void bus() throws Exception {
        s = session("ADMIN");
        device = device(s.tenantId());
        t = Instant.now().truncatedTo(ChronoUnit.MINUTES).minus(2, ChronoUnit.HOURS);
    }

    @Test
    void oneIsDetected() throws Exception {
        reading("ALC-1", t, "1", true);
        JsonNode d = data(alcohol(device, null, null).andExpect(status().isOk()));
        assertThat(d.at("/deviceId").asLong()).isEqualTo(device);
        assertThat(d.at("/sensorId").asText()).isEqualTo("ALC-1");
        assertThat(d.at("/sensorName").asText()).isEqualTo("Alcohol Sensor");
        assertThat(d.at("/sensorData").asText()).isEqualTo("1");
        assertThat(d.at("/alcoholDetected").asBoolean()).isTrue();
        assertThat(d.at("/detectionStatus").asText()).isEqualTo("DETECTED");
        assertThat(Instant.parse(d.at("/timestamp").asText())).isEqualTo(t);
    }

    @Test
    void zeroIsNotDetected() throws Exception {
        reading("ALC-1", t, "0", true);
        JsonNode d = data(alcohol(device, null, null).andExpect(status().isOk()));
        assertThat(d.at("/alcoholDetected").isBoolean()).isTrue();
        assertThat(d.at("/alcoholDetected").asBoolean()).isFalse();
        assertThat(d.at("/detectionStatus").asText()).isEqualTo("NOT_DETECTED");
    }

    @Test
    void surroundingWhitespaceIsTrimmedButTheStoredValueIsReturnedUnchanged() throws Exception {
        reading("ALC-1", t, " 1 ", true);
        JsonNode d = data(alcohol(device, null, null));
        assertThat(d.at("/detectionStatus").asText()).isEqualTo("DETECTED");
        assertThat(d.at("/alcoholDetected").asBoolean()).isTrue();
        assertThat(d.at("/sensorData").asText()).isEqualTo(" 1 ");
        assertThat(jdbc.queryForObject("SELECT sensor_data FROM dbo.sensor WHERE device_id = ?", String.class, device))
                .isEqualTo(" 1 ");
    }

    @Test
    void twoIsInvalid() throws Exception {
        assertInvalid("2");
    }

    @Test
    void minusOneIsInvalid() throws Exception {
        assertInvalid("-1");
    }

    @Test
    void emptyValueIsInvalid() throws Exception {
        assertInvalid("");
    }

    @Test
    void noAlcoholReadingIsNoReadingNotNotDetected() throws Exception {
        // Readings of other sensor types do not count.
        jdbc.update("""
                INSERT INTO dbo.sensor (sensor_id, sensor_sub_id, tenant_id, tenant_name, device_id, [timestamp], sensor_data, active_status)
                SELECT 'SMOKE-1', 1, d.tenant_id, t.name, d.id, ?, '0', 1
                FROM dbo.devices d JOIN dbo.tenants t ON t.id = d.tenant_id WHERE d.id = ?""", utc(t), device);
        JsonNode d = data(alcohol(device, null, null).andExpect(status().isOk()));
        assertNoReading(d);
    }

    @Test
    void inactiveReadingsAreIgnored() throws Exception {
        reading("ALC-1", t, "1", false);
        assertNoReading(data(alcohol(device, null, null)));

        // A newer inactive reading never hides the latest active one.
        reading("ALC-1", t.minusSeconds(60), "0", true);
        reading("ALC-1", t.plusSeconds(60), "1", false);
        JsonNode d = data(alcohol(device, null, null));
        assertThat(d.at("/detectionStatus").asText()).isEqualTo("NOT_DETECTED");
        assertThat(Instant.parse(d.at("/timestamp").asText())).isEqualTo(t.minusSeconds(60));
    }

    @Test
    void deviceOfAnotherTenantIsNotFound() throws Exception {
        Session other = session("ADMIN");
        long foreign = device(other.tenantId());
        reading(foreign, "ALC-1", t, "1", true);
        alcohol(foreign, null, null).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.extend.errorCode").value("NOT_FOUND"));
        // The owner sees it.
        get_("/api/v1/devices/" + foreign + "/sensors/alcohol", other.token()).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.detectionStatus").value("DETECTED"));
    }

    @Test
    void requiresAuthenticationAndSensorRead() throws Exception {
        get_("/api/v1/devices/" + device + "/sensors/alcohol", null).andExpect(status().isUnauthorized());
        Session noSensor = sessionWith("OPERATOR", "device.read");
        get_("/api/v1/devices/" + device(noSensor.tenantId()) + "/sensors/alcohol", noSensor.token())
                .andExpect(status().isForbidden());
        Session reader = sessionWith("OPERATOR", "sensor.read");
        get_("/api/v1/devices/" + device(reader.tenantId()) + "/sensors/alcohol", reader.token())
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.detectionStatus").value("NO_READING"));
    }

    @Test
    void dateRangeReturnsTheLatestReadingInsideTheRange() throws Exception {
        reading("ALC-1", t, "0", true);
        reading("ALC-1", t.plus(1, ChronoUnit.HOURS), "1", true);

        // No range: the latest reading ever.
        assertThat(data(alcohol(device, null, null)).at("/detectionStatus").asText()).isEqualTo("DETECTED");

        // Range covering only the first reading.
        JsonNode first = data(alcohol(device, t.minusSeconds(60), t.plusSeconds(60)).andExpect(status().isOk()));
        assertThat(first.at("/detectionStatus").asText()).isEqualTo("NOT_DETECTED");
        assertThat(Instant.parse(first.at("/timestamp").asText())).isEqualTo(t);

        // fromUtc is inclusive, toUtc exclusive.
        assertThat(data(alcohol(device, t, t.plusSeconds(1))).at("/detectionStatus").asText()).isEqualTo("NOT_DETECTED");
        assertNoReading(data(alcohol(device, t.minusSeconds(60), t)));

        // Range covering both: the later one.
        assertThat(data(alcohol(device, t.minusSeconds(60), t.plus(2, ChronoUnit.HOURS))).at("/detectionStatus").asText())
                .isEqualTo("DETECTED");

        // Range with no reading.
        assertNoReading(data(alcohol(device, t.minus(10, ChronoUnit.DAYS), t.minus(9, ChronoUnit.DAYS))));

        // Invalid range.
        alcohol(device, t, t).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.extend.errorCode").value("INVALID_VALUE"));
    }

    @Test
    void readingsSentThroughTheIngestionApiAreDetected() throws Exception {
        Map<String, Object> r = Map.of("sensorId", "ALC-1", "sensorSubId", 5, "deviceId", device,
                "timestamp", t.toString(), "sensorData", "1");
        call("POST", "/api/v1/sensors/readings", s.token(), null, Map.of("readings", List.of(r)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.created").value(1));
        assertThat(data(alcohol(device, null, null)).at("/detectionStatus").asText()).isEqualTo("DETECTED");
    }

    // ---- helpers -------------------------------------------------------------------------------------------

    private void assertInvalid(String value) throws Exception {
        reading("ALC-1", t, value, true);
        JsonNode d = data(alcohol(device, null, null).andExpect(status().isOk()));
        assertThat(d.at("/detectionStatus").asText()).isEqualTo("INVALID_READING");
        assertThat(d.at("/alcoholDetected").isNull()).isTrue();
        assertThat(d.at("/sensorData").asText()).isEqualTo(value);
        assertThat(d.at("/sensorId").asText()).isEqualTo("ALC-1");
    }

    private static void assertNoReading(JsonNode d) {
        assertThat(d.at("/detectionStatus").asText()).isEqualTo("NO_READING");
        assertThat(d.at("/alcoholDetected").isNull()).isTrue();
        assertThat(d.at("/sensorId").isNull()).isTrue();
        assertThat(d.at("/sensorData").isNull()).isTrue();
        assertThat(d.at("/timestamp").isNull()).isTrue();
    }

    private JsonNode data(ResultActions result) throws Exception {
        return body(result).at("/data");
    }

    private ResultActions alcohol(long deviceId, Instant from, Instant to) throws Exception {
        String url = "/api/v1/devices/" + deviceId + "/sensors/alcohol";
        if (from != null) {
            url += "?fromUtc=" + from + "&toUtc=" + to;
        }
        return get_(url, s.token());
    }

    private long device(long tenantId) {
        Long group = jdbc.queryForObject("INSERT INTO dbo.device_groups (tenant_id, name) OUTPUT INSERTED.id VALUES (?, 'Buses')",
                Long.class, tenantId);
        String terminal = "BUS" + UUID.randomUUID().toString().replace("-", "").substring(0, 12).toUpperCase();
        return jdbc.queryForObject("""
                INSERT INTO dbo.devices (tenant_id, group_id, name, terminal_no, protocol_code) OUTPUT INSERTED.id
                VALUES (?, ?, 'Bus', ?, 1)""", Long.class, tenantId, group, terminal);
    }

    private void reading(String sensorId, Instant time, String value, boolean active) {
        reading(device, sensorId, time, value, active);
    }

    private void reading(long deviceId, String sensorId, Instant time, String value, boolean active) {
        jdbc.update("""
                INSERT INTO dbo.sensor (sensor_id, sensor_sub_id, tenant_id, tenant_name, device_id, [timestamp], sensor_data, active_status)
                SELECT ?, 5, d.tenant_id, t.name, d.id, ?, ?, ?
                FROM dbo.devices d JOIN dbo.tenants t ON t.id = d.tenant_id WHERE d.id = ?""",
                sensorId, utc(time), value, active, deviceId);
    }

    private static LocalDateTime utc(Instant time) {
        return LocalDateTime.ofInstant(time, ZoneOffset.UTC);
    }
}
