package com.safefare.fleet.mobile;

import com.fasterxml.jackson.databind.JsonNode;
import com.safefare.fleet.asset.Device;
import com.safefare.fleet.reference.AlarmType;
import com.safefare.fleet.support.OperationsTestBase;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class MobileIntegrationTest extends OperationsTestBase {

    private static final int AI_PHONE = 990901;
    private static final int ROUTINE_SPEED = 990902;

    private Session s;
    private Device bus;
    private long driverId;

    @BeforeEach
    void fixtures() throws Exception {
        s = session("FLEET OWNER");
        bus = device(s, "Mobile Bus 1");
        alarmType(AI_PHONE, "IT Mobile Phone Call", (short) 4, (short) 3);
        alarmType(ROUTINE_SPEED, "IT Mobile Overspeed", AlarmType.CATEGORY_GENERAL, (short) 2);
        Instant t = now().minus(Duration.ofHours(3));
        alarm(s, bus.getId(), AI_PHONE, t, 1);                    // HIGH, AI
        alarm(s, bus.getId(), AI_PHONE, t.plusSeconds(60), 1);    // HIGH, AI
        alarm(s, bus.getId(), ROUTINE_SPEED, t.plusSeconds(120), 1); // HIGH, alarm
        alarm(s, bus.getId(), ROUTINE_SPEED, t.plusSeconds(180), 2); // MEDIUM, alarm
        alarm(s, bus.getId(), AI_PHONE, t.plusSeconds(240), 3);   // LOW, AI
        alarm(s, bus.getId(), AI_PHONE, now().minus(Duration.ofDays(20)), 1); // outside the default 7 days

        driverId = data(postAs(s.token(), "/api/v1/drivers", map("name", "Mobile Driver"))
                .andExpect(status().isCreated())).path("id").asLong();
    }

    @Test
    void alertSeveritySummaryAndLists() throws Exception {
        JsonNode r = data(getAs(s.token(), "/api/v1/mobile/alerts/severity-summary", "preview", "2")
                .andExpect(status().isOk()));
        assertThat(r.at("/totalAlerts").asInt()).isEqualTo(5);
        assertThat(r.at("/totalAiEvents").asInt()).isEqualTo(3);
        assertThat(r.at("/totalAlarms").asInt()).isEqualTo(2);
        assertThat(r.at("/severities").findParents("severityLevel").stream().filter(n -> n.has("alerts"))
                .map(n -> n.path("severity").asText())).containsExactly("HIGH", "MEDIUM", "LOW", "NORMAL");
        assertThat(r.at("/severities").findValuesAsText("alerts")).containsExactly("3", "1", "1", "0");
        assertThat(r.at("/severities/0/aiEvents").asInt()).isEqualTo(2);
        assertThat(r.at("/severities/0/alarms").asInt()).isEqualTo(1);
        assertThat(r.at("/severities/0/open").asInt()).isEqualTo(3);
        assertThat(r.at("/severities/0/latest").size()).isEqualTo(2);
        assertThat(r.at("/severities/0/latest/0/severity").asText()).isEqualTo("HIGH");

        JsonNode high = body(getAs(s.token(), "/api/v1/mobile/alerts", "severity", "high").andExpect(status().isOk()));
        assertThat(high.at("/total").asInt()).isEqualTo(3);
        JsonNode highAi = body(getAs(s.token(), "/api/v1/mobile/ai-events", "severity", "HIGH").andExpect(status().isOk()));
        assertThat(highAi.at("/total").asInt()).isEqualTo(2);
        assertThat(highAi.at("/data/0/category").asText()).isEqualTo("AI_EVENT");
        JsonNode alarms = body(getAs(s.token(), "/api/v1/mobile/alarms").andExpect(status().isOk()));
        assertThat(alarms.at("/total").asInt()).isEqualTo(2);
        assertThat(alarms.at("/data/0/category").asText()).isEqualTo("ALARM");
        assertThat(alarms.at("/data/0/severity").asText()).isEqualTo("MEDIUM");

        getAs(s.token(), "/api/v1/mobile/alerts", "severity", "CRITICAL").andExpect(status().isBadRequest());
        getAs(s.token(), "/api/v1/mobile/alerts", "category", "OTHER").andExpect(status().isBadRequest());
    }

    @Test
    void tripsByStage() throws Exception {
        Instant now = now();
        long current = trip("IN_PROGRESS", now.minus(Duration.ofHours(1)), now.plus(Duration.ofHours(1)), null);
        long upcoming = trip("ACCEPTED", now.plus(Duration.ofHours(5)), now.plus(Duration.ofHours(7)), null);
        trip("ASSIGNED", now.plus(Duration.ofDays(20)), now.plus(Duration.ofDays(20).plusHours(2)), null); // beyond 7 days
        long completed = trip("COMPLETED", now.minus(Duration.ofHours(6)), now.minus(Duration.ofHours(4)),
                now.minus(Duration.ofHours(4)));
        trip("CANCELLED", now.plus(Duration.ofHours(2)), now.plus(Duration.ofHours(3)), null);

        JsonNode sum = data(getAs(s.token(), "/api/v1/mobile/trips/summary").andExpect(status().isOk()));
        assertThat(sum.at("/stages").findValuesAsText("stage")).containsExactly("CURRENT", "UPCOMING", "COMPLETED");
        assertThat(sum.at("/stages").findValuesAsText("count")).containsExactly("1", "1", "1");
        assertThat(sum.at("/stages/0/latest/0/id").asLong()).isEqualTo(current);

        assertThat(body(getAs(s.token(), "/api/v1/mobile/trips", "stage", "upcoming").andExpect(status().isOk()))
                .at("/data/0/id").asLong()).isEqualTo(upcoming);
        assertThat(body(getAs(s.token(), "/api/v1/mobile/trips", "stage", "UPCOMING", "upcomingDays", "30")
                .andExpect(status().isOk())).at("/total").asInt()).isEqualTo(2);
        assertThat(body(getAs(s.token(), "/api/v1/mobile/trips", "stage", "COMPLETED").andExpect(status().isOk()))
                .at("/data/0/id").asLong()).isEqualTo(completed);
        getAs(s.token(), "/api/v1/mobile/trips", "stage", "LATER").andExpect(status().isBadRequest());

        JsonNode home = data(getAs(s.token(), "/api/v1/mobile/home").andExpect(status().isOk()));
        assertThat(home.at("/alerts/totalAlerts").asInt()).isEqualTo(5);
        assertThat(home.at("/trips/stages/1/count").asInt()).isEqualTo(1);
    }

    private long trip(String status, Instant start, Instant end, Instant completedAt) {
        return jdbc.queryForObject("""
                INSERT INTO dbo.dispatches (tenant_id, device_id, driver_id, title, scheduled_start, scheduled_end, status,
                                            started_at, completed_at)
                OUTPUT inserted.id VALUES (?, ?, ?, 'Mobile trip', ?, ?, ?, ?, ?)
                """, Long.class, s.tenantId(), bus.getId(), driverId, ts(start), ts(end), status,
                "IN_PROGRESS".equals(status) || completedAt != null ? ts(start) : null,
                completedAt == null ? null : ts(completedAt));
    }
}
