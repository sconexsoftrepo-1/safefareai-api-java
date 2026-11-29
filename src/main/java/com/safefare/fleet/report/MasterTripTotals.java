package com.safefare.fleet.report;

import com.safefare.fleet.common.geo.Geo;
import com.safefare.fleet.monitor.TelemetryRepository.PositionRow;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.util.List;

/**
 * Totals of a dispatch journey calculated from the stored GPS points in its window, never by adding up dbo.trips rows:
 * each point is stored once (PK device + time), so overlapping or partial GPS trips cannot be counted twice.
 * Steps implying more than 250 km/h are GPS jumps and add no distance (same rule as TripBuilder); steps longer than
 * {@code maxGap} are signal loss, counted as gap time and neither driving nor idle. Pure function.
 */
final class MasterTripTotals {

    static final double MAX_STEP_KMH = 250;

    record Totals(BigDecimal distanceKm, long drivingSeconds, long idleSeconds, long gapSeconds, Float maxSpeedKmh,
                  Float avgSpeedKmh, Double avgMovingSpeedKmh, int pointCount, BigDecimal odometerStartKm,
                  BigDecimal odometerEndKm, Double startLat, Double startLon, Double endLat, Double endLon) {
    }

    private MasterTripTotals() {
    }

    static Totals compute(List<PositionRow> rows, double movingKmh, Duration maxGap) {
        double km = 0;
        long driving = 0;
        long idle = 0;
        long gap = 0;
        Float max = null;
        double movingWeighted = 0;
        long movingSeconds = 0;
        BigDecimal odoStart = null;
        BigDecimal odoEnd = null;
        for (int i = 0; i < rows.size(); i++) {
            PositionRow p = rows.get(i);
            if (p.speedKmh() != null && (max == null || p.speedKmh() > max)) {
                max = p.speedKmh();
            }
            if (p.mileageKm() != null) {
                if (odoStart == null) {
                    odoStart = p.mileageKm();
                }
                odoEnd = p.mileageKm();
            }
            if (i == 0) {
                continue;
            }
            PositionRow a = rows.get(i - 1);
            long seconds = Duration.between(a.deviceTime(), p.deviceTime()).getSeconds();
            if (seconds <= 0) {
                continue;
            }
            double step = Geo.km(a.lat(), a.lon(), p.lat(), p.lon());
            if (step / seconds * 3600 <= MAX_STEP_KMH) {
                km += step;
            }
            if (seconds > maxGap.getSeconds()) {
                gap += seconds;
                continue;
            }
            boolean moving = moving(a, movingKmh) || moving(p, movingKmh);
            if (moving) {
                driving += seconds;
                float v = a.speedKmh() == null ? 0 : a.speedKmh();
                if (v > 0) {
                    movingWeighted += v * seconds;
                    movingSeconds += seconds;
                }
            } else {
                idle += seconds;
            }
        }
        BigDecimal distance = BigDecimal.valueOf(km).setScale(3, RoundingMode.HALF_UP);
        PositionRow first = rows.isEmpty() ? null : rows.get(0);
        PositionRow last = rows.isEmpty() ? null : rows.get(rows.size() - 1);
        return new Totals(distance, driving, idle, gap, max,
                driving == 0 ? null : (float) TripReportService.round1(km / driving * 3600),
                movingSeconds == 0 ? null : TripReportService.round1(movingWeighted / movingSeconds), rows.size(),
                odoStart, odoEnd, first == null ? null : first.lat(), first == null ? null : first.lon(),
                last == null ? null : last.lat(), last == null ? null : last.lon());
    }

    private static boolean moving(PositionRow p, double movingKmh) {
        return p.speedKmh() != null && p.speedKmh() >= movingKmh;
    }
}
