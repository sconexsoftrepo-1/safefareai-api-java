package com.safefare.fleet.sensor;

import com.fasterxml.jackson.databind.JsonNode;
import com.safefare.fleet.support.RbacTestSupport;
import com.safefare.fleet.user.User;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.ResultActions;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** SENSOR notifications to ADMIN and FLEET OWNER users when a sensor value changes. */
class SensorChangeAlertIntegrationTest extends RbacTestSupport {

    private Session admin;
    private User owner;
    private User operator;
    private long device;
    private Instant t;

    @BeforeEach
    void setUp() throws Exception {
        admin = session("ADMIN");
        String domain = admin.tenant().getCode().toLowerCase() + ".test";
        owner = userWithoutGrants(admin.tenant(), "FLEET OWNER", "owner@" + domain);
        operator = userWithoutGrants(admin.tenant(), "OPERATOR", "operator@" + domain);
        Long group = jdbc.queryForObject("INSERT INTO dbo.device_groups (tenant_id, name) OUTPUT INSERTED.id VALUES (?, 'Buses')",
                Long.class, admin.tenantId());
        device = jdbc.queryForObject("""
                INSERT INTO dbo.devices (tenant_id, group_id, name, terminal_no, protocol_code) OUTPUT INSERTED.id
                VALUES (?, ?, 'AP29Z0001', ?, 1)""", Long.class, admin.tenantId(), group,
                "ALR" + UUID.randomUUID().toString().replace("-", "").substring(0, 12));
        t = Instant.now().truncatedTo(ChronoUnit.MINUTES).minus(2, ChronoUnit.HOURS);
    }

    @Test
    void aChangedValueNotifiesAdminAndFleetOwnerWithPreviousAndNewValue() throws Exception {
        ingest(r("IR-01", 3, t, "12")).andExpect(jsonPath("$.data.alertsSent").value(0)); // first reading
        ingest(r("IR-01", 3, t.plus(5, ChronoUnit.MINUTES), "17")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.alertsSent").value(2));

        assertThat(sensorAlerts(admin.user().getId())).isEqualTo(1);
        assertThat(sensorAlerts(owner.getId())).isEqualTo(1);
        assertThat(sensorAlerts(operator.getId())).isZero();

        JsonNode n = body(get_("/api/v1/notifications?type=SENSOR", admin.token()).andExpect(status().isOk())).at("/data/0");
        assertThat(n.at("/title").asText()).isEqualTo("IR Sensor IR-01 changed on AP29Z0001");
        assertThat(n.at("/body").asText()).contains("12 -> 17");
        assertThat(n.at("/refType").asText()).isEqualTo("DEVICE");
        assertThat(n.at("/refId").asText()).isEqualTo(String.valueOf(device));
        assertThat(n.at("/severity").asInt()).isEqualTo(4);
        assertThat(n.at("/details/previousValue").asText()).isEqualTo("12");
        assertThat(n.at("/details/newValue").asText()).isEqualTo("17");
        assertThat(n.at("/details/previousTimestamp").asText()).isEqualTo(t.toString());
        assertThat(n.at("/details/newTimestamp").asText()).isEqualTo(t.plus(5, ChronoUnit.MINUTES).toString());
        assertThat(n.at("/details/sensorName").asText()).isEqualTo("IR Sensor");

        // The fleet owner sees it in their own inbox.
        String ownerToken = login(admin.tenant(), owner.getEmail());
        get_("/api/v1/notifications?type=SENSOR", ownerToken)
                .andExpect(jsonPath("$.data[0].details.newValue").value("17"));
    }

    @Test
    void jsonValuesListTheChangedFields() throws Exception {
        ingest(r("IR-01", 3, t, "{\"in\":12,\"out\":0,\"count\":12}"));
        ingest(r("IR-01", 3, t.plus(5, ChronoUnit.MINUTES), "{\"in\":6,\"out\":1,\"count\":17}"));
        JsonNode d = body(get_("/api/v1/notifications?type=SENSOR", admin.token())).at("/data/0/details");
        assertThat(d.at("/changes").findValuesAsText("field")).containsExactly("in", "out", "count");
        assertThat(d.at("/changes/2/previous").asInt()).isEqualTo(12);
        assertThat(d.at("/changes/2/current").asInt()).isEqualTo(17);
        assertThat(body(get_("/api/v1/notifications?type=SENSOR", admin.token())).at("/data/0/body").asText())
                .contains("Changed: in 12 -> 6, out 0 -> 1, count 12 -> 17");
    }

    @Test
    void noAlertForUnchangedValuesRetriesOrLateData() throws Exception {
        ingest(r("PRS-01", 4, t, "OCCUPIED"));
        ingest(r("PRS-01", 4, t.plusSeconds(60), "OCCUPIED")).andExpect(jsonPath("$.data.alertsSent").value(0));
        ingest(r("PRS-01", 4, t.plusSeconds(60), "OCCUPIED")).andExpect(jsonPath("$.data.duplicates").value(1))
                .andExpect(jsonPath("$.data.alertsSent").value(0));
        // An older reading arriving late does not change the current value.
        ingest(r("PRS-01", 4, t.minusSeconds(60), "EMPTY")).andExpect(jsonPath("$.data.alertsSent").value(0));
        // Inactive readings are never compared.
        Map<String, Object> inactive = r("PRS-01", 4, t.plusSeconds(120), "EMPTY");
        inactive.put("activeStatus", false);
        ingest(inactive).andExpect(jsonPath("$.data.alertsSent").value(0));
        assertThat(sensorAlerts(admin.user().getId())).isZero();
    }

    @Test
    void severalReadingsOfOneSensorInABatchGiveOneAlert() throws Exception {
        ingest(r("ULT-01", 2, t, "160"));
        ingest(r("ULT-01", 2, t.plusSeconds(10), "170"), r("ULT-01", 2, t.plusSeconds(20), "180"),
                r("ULT-01", 2, t.plusSeconds(30), "190")).andExpect(jsonPath("$.data.alertsSent").value(2));
        JsonNode d = body(get_("/api/v1/notifications?type=SENSOR", admin.token())).at("/data/0/details");
        assertThat(d.at("/previousValue").asText()).isEqualTo("160");
        assertThat(d.at("/newValue").asText()).isEqualTo("190");
    }

    @Test
    void aSmokeAlarmIsSevere() throws Exception {
        ingest(r("SMK-01", 1, t, "{\"smoke_ppm\":9,\"alarm\":false}"));
        ingest(r("SMK-01", 1, t.plusSeconds(30), "{\"smoke_ppm\":180,\"alarm\":true}"));
        get_("/api/v1/notifications?type=SENSOR", admin.token()).andExpect(jsonPath("$.data[0].severity").value(1));
    }

    private long sensorAlerts(long userId) {
        return count("SELECT COUNT(*) FROM dbo.notifications WHERE user_id = ? AND type = 'SENSOR'", userId);
    }

    private Map<String, Object> r(String sensorId, int type, Instant time, String data) {
        Map<String, Object> m = new HashMap<>();
        m.put("sensorId", sensorId);
        m.put("sensorSubId", type);
        m.put("deviceId", device);
        m.put("timestamp", time.toString());
        m.put("sensorData", data);
        return m;
    }

    @SafeVarargs
    private ResultActions ingest(Map<String, Object>... readings) throws Exception {
        return call("POST", "/api/v1/sensors/readings", admin.token(), null,
                Map.of("readings", new ArrayList<>(List.of(readings)))).andExpect(status().isOk());
    }
}
