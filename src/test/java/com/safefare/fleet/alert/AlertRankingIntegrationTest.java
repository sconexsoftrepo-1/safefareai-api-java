package com.safefare.fleet.alert;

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

class AlertRankingIntegrationTest extends OperationsTestBase {

    private static final int PHONE = 990801;
    private static final int COLLISION = 990802;
    private static final int OVERSPEED = 990803;
    private static final int NEVER = 990804;

    private Session s;
    private Device bus;
    private Device other;

    @BeforeEach
    void fixtures() throws Exception {
        s = session("FLEET OWNER");
        bus = device(s, "Ranking Bus 1");
        other = device(s, "Ranking Bus 2");
        alarmType(PHONE, "IT Rank Phone Call", (short) 4, (short) 3);
        alarmType(COLLISION, "IT Rank Collision", (short) 2, (short) 1);
        alarmType(OVERSPEED, "IT Rank Overspeed", AlarmType.CATEGORY_GENERAL, (short) 2);
        alarmType(NEVER, "IT Rank Never Detected", (short) 2, (short) 3);

        Instant t = now().minus(Duration.ofHours(5));
        // phone call x4 on two buses, collision x2, overspeed x1
        for (int i = 0; i < 3; i++) {
            alarm(s, bus.getId(), PHONE, t.plusSeconds(i * 60L), 3);
        }
        alarm(s, other.getId(), PHONE, t.plusSeconds(600), 3);
        alarm(s, bus.getId(), COLLISION, t.plusSeconds(700), 1);
        alarm(s, bus.getId(), COLLISION, t.plusSeconds(800), 1);
        alarm(s, other.getId(), OVERSPEED, t.plusSeconds(900), 2);
        // outside the window
        alarm(s, bus.getId(), OVERSPEED, now().minus(Duration.ofDays(20)), 2);
    }

    @Test
    void ranksTypesByDetectionsDescending() throws Exception {
        JsonNode r = data(getAs(s.token(), "/api/v1/alerts/ranking").andExpect(status().isOk()));

        assertThat(r.at("/totalDetections").asInt()).isEqualTo(7);
        assertThat(r.at("/typesDetected").asInt()).isEqualTo(3);
        JsonNode items = r.at("/items");
        assertThat(items.findValuesAsText("alarmName"))
                .containsExactly("IT Rank Phone Call", "IT Rank Collision", "IT Rank Overspeed");
        assertThat(items.findValuesAsText("detections")).containsExactly("4", "2", "1");
        assertThat(items.findValuesAsText("rank")).containsExactly("1", "2", "3");
        assertThat(items.get(0).at("/vehicles").asInt()).isEqualTo(2);
        assertThat(items.get(0).at("/percent").asDouble()).isEqualTo(57.1);
        assertThat(items.get(0).at("/kind").asText()).isEqualTo("AI");
        assertThat(items.get(1).at("/severe").asInt()).isEqualTo(2);
        assertThat(items.get(2).at("/kind").asText()).isEqualTo("ROUTINE");
    }

    @Test
    void filtersLimitAndZeroTypes() throws Exception {
        JsonNode oneBus = data(getAs(s.token(), "/api/v1/alerts/ranking", "deviceIds", other.getId().toString())
                .andExpect(status().isOk()));
        assertThat(oneBus.at("/totalDetections").asInt()).isEqualTo(2);
        assertThat(oneBus.at("/items").findValuesAsText("rank")).containsExactly("1", "1"); // tie shares rank 1

        JsonNode top = data(getAs(s.token(), "/api/v1/alerts/ranking", "limit", "1").andExpect(status().isOk()));
        assertThat(top.at("/items").size()).isEqualTo(1);
        assertThat(top.at("/totalDetections").asInt()).isEqualTo(7);

        JsonNode withZero = data(getAs(s.token(), "/api/v1/alerts/ranking", "includeZero", "true",
                "alarmTypeIds", PHONE + "," + NEVER).andExpect(status().isOk()));
        assertThat(withZero.at("/items").findValuesAsText("alarmName"))
                .containsExactly("IT Rank Phone Call", "IT Rank Never Detected");
        assertThat(withZero.at("/items/1/detections").asInt()).isZero();

        JsonNode routine = data(getAs(s.token(), "/api/v1/alerts/ranking", "kind", "ROUTINE")
                .andExpect(status().isOk()));
        assertThat(routine.at("/items").findValuesAsText("alarmName")).containsExactly("IT Rank Overspeed");

        getAs(s.token(), "/api/v1/alerts/ranking", "kind", "OTHER").andExpect(status().isBadRequest());
    }

    @Test
    void namesOnlyByCountDescending() throws Exception {
        JsonNode r = data(getAs(s.token(), "/api/v1/alerts/ranking/names").andExpect(status().isOk()));
        assertThat(r.findValuesAsText("name"))
                .containsExactly("IT Rank Phone Call", "IT Rank Collision", "IT Rank Overspeed");
        assertThat(r.findValuesAsText("count")).containsExactly("4", "2", "1");
        assertThat(r.get(0).size()).isEqualTo(2); // only name and count

        JsonNode top = data(getAs(s.token(), "/api/v1/alerts/ranking/names", "limit", "2", "kind", "AI")
                .andExpect(status().isOk()));
        assertThat(top.findValuesAsText("name")).containsExactly("IT Rank Phone Call", "IT Rank Collision");
    }

    @Test
    void otherTenantsAlertsAreNotCounted() throws Exception {
        JsonNode r = data(getAs(session("FLEET OWNER").token(), "/api/v1/alerts/ranking")
                .andExpect(status().isOk()));
        assertThat(r.at("/totalDetections").asInt()).isZero();
    }
}
