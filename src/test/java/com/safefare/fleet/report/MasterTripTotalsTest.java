package com.safefare.fleet.report;

import com.safefare.fleet.monitor.TelemetryRepository.PositionRow;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

class MasterTripTotalsTest {

    private static final Instant T0 = Instant.parse("2026-11-20T03:00:00Z");
    private static final double KM_PER_LON_DEG = 111.32 * Math.cos(Math.toRadians(17.4));

    private static PositionRow p(int second, double km, float speed, Double mileage) {
        return new PositionRow(1, 1, T0.plusSeconds(second), 17.4, 78.4 + km / KM_PER_LON_DEG, speed, null, null,
                mileage == null ? null : BigDecimal.valueOf(mileage), null, null, null, false, null);
    }

    @Test
    void drivingIdleGapAndDistance() {
        List<PositionRow> rows = new ArrayList<>();
        // 10 minutes driving at 36 km/h (6 km), one point every 15 s
        for (int s = 0; s <= 600; s += 15) {
            rows.add(p(s, s / 100.0, 36, 1000 + s / 100.0));
        }
        // 5 minutes idle at the same place
        for (int s = 615; s <= 900; s += 15) {
            rows.add(p(s, 6, 0, 1006.0));
        }
        // GPS loss of 20 minutes, then 2 more km
        rows.add(p(900 + 1200, 8, 36, 1008.0));
        MasterTripTotals.Totals t = MasterTripTotals.compute(rows, 5, Duration.ofMinutes(3));
        assertThat(t.distanceKm().doubleValue()).isCloseTo(8.0, within(0.01));
        assertThat(t.drivingSeconds()).isEqualTo(600 + 15); // includes the step into the first idle point
        assertThat(t.idleSeconds()).isEqualTo(900 - 615);
        assertThat(t.gapSeconds()).isEqualTo(1200);
        assertThat(t.maxSpeedKmh()).isEqualTo(36f);
        assertThat(t.odometerStartKm()).isEqualByComparingTo("1000");
        assertThat(t.odometerEndKm()).isEqualByComparingTo("1008");
        assertThat(t.pointCount()).isEqualTo(rows.size());
    }

    @Test
    void gpsJumpAddsNoDistance() {
        List<PositionRow> rows = List.of(p(0, 0, 30, null), p(15, 0.125, 30, null),
                p(30, 50, 30, null), // 50 km in 15 s: a GPS jump
                p(45, 0.375, 30, null));
        MasterTripTotals.Totals t = MasterTripTotals.compute(rows, 5, Duration.ofMinutes(3));
        assertThat(t.distanceKm().doubleValue()).isCloseTo(0.125, within(0.01));
    }

    @Test
    void emptyWindow() {
        MasterTripTotals.Totals t = MasterTripTotals.compute(List.of(), 5, Duration.ofMinutes(3));
        assertThat(t.distanceKm()).isEqualByComparingTo("0");
        assertThat(t.pointCount()).isZero();
        assertThat(t.startLat()).isNull();
    }
}
