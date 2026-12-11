package com.safefare.fleet.push;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class AlertPushTextTest {

    @Test
    void overspeedTitleAndBody() {
        Map<String, String> d = Map.of("severityName", "CRITICAL", "alarmName", "Overspeed", "kind", "OVERSPEED",
                "vehicleName", "School Bus 12", "vehicleNumber", "TS09 UB 4521", "driverName", "Ravi Kumar",
                "speedKmh", "92", "speedLimit", "60");
        assertThat(AlertPushText.title(d)).isEqualTo("Critical · Overspeed");
        assertThat(AlertPushText.body(d))
                .isEqualTo("Speeding at 92 km/h (limit 60 km/h) • School Bus 12 · TS09 UB 4521 • Ravi Kumar");
    }

    @Test
    void withoutSeverityDriverOrPlate() {
        Map<String, String> d = Map.of("alarmName", "Video Loss", "vehicleName", "Bus 3", "terminalNo", "018800012345");
        assertThat(AlertPushText.title(d)).isEqualTo("Video Loss");
        assertThat(AlertPushText.body(d)).isEqualTo("Device issue: Video Loss • Bus 3 · 018800012345");
    }

    @Test
    void whatHappened() {
        assertThat(AlertPushText.whatHappened(Map.of("alarmName", "SOS(Driver)"))).isEqualTo("Emergency (SOS) raised");
        assertThat(AlertPushText.whatHappened(Map.of("alarmName", "Forward Collision", "speedKmh", "64")))
                .isEqualTo("Possible collision detected at 64 km/h");
        assertThat(AlertPushText.whatHappened(Map.of("alarmName", "Yawning"))).isEqualTo("Driver fatigue detected");
        assertThat(AlertPushText.whatHappened(Map.of("alarmName", "Phone Call"))).isEqualTo("Driver distraction: Phone Call");
        assertThat(AlertPushText.whatHappened(Map.of("alarmName", "Idle", "durationSeconds", "720")))
                .isEqualTo("Vehicle idling for 12 min");
        assertThat(AlertPushText.whatHappened(Map.of("alarmName", "Exit Geofence", "geofenceName", "Depot - Uppal")))
                .isEqualTo("Left Depot - Uppal");
        assertThat(AlertPushText.whatHappened(Map.of("alarmName", "Overspeed", "message", "Custom text")))
                .isEqualTo("Custom text");
    }

    @Test
    void putLeavesOutEmptyValuesAndWritesStrings() {
        Map<String, String> m = new LinkedHashMap<>();
        PushDispatcher.put(m, "driverName", null);
        PushDispatcher.put(m, "a", " ");
        PushDispatcher.put(m, "b", "Unassigned");
        PushDispatcher.put(m, "c", "-");
        PushDispatcher.put(m, "severity", (short) 1);
        PushDispatcher.put(m, "alarmTime", Instant.parse("2026-12-09T10:15:00Z"));
        assertThat(m).containsExactly(Map.entry("severity", "1"), Map.entry("alarmTime", "2026-12-09T10:15:00Z"));
    }

    @Test
    void tokensAreMaskedInLogs() {
        assertThat(FcmSender.mask("fso_-pyg:APA91bABCDEFGH12345678")).isEqualTo("…12345678");
    }
}
