package com.safefare.fleet.sensor;

import com.safefare.fleet.sensor.StopGeometry.LatLon;
import com.safefare.fleet.sensor.StopVisitDetector.Position;
import com.safefare.fleet.sensor.StopVisitDetector.Stop;
import com.safefare.fleet.sensor.StopVisitDetector.Visit;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** Stop-arrival detection from GPS positions: entry, dwell, hysteresis, gaps, several stops. No database. */
class StopVisitDetectorTest {

    private static final Instant T0 = Instant.parse("2026-11-02T09:00:00Z");
    /** ~111 m per 0.001 degree of latitude. */
    private static final double LAT_A = 17.385000;
    private static final double LON_A = 78.486700;
    private static final Stop STOP_A = point(1, "Stop A", LAT_A, LON_A);
    private static final Stop STOP_B = point(2, "Stop B", 17.390000, 78.490000);

    private final StopVisitDetector detector =
            new StopVisitDetector(30, Duration.ofSeconds(20), 5, Duration.ofMinutes(3));

    @Test
    void dwellingAtAStopIsOneVisitWithEntryBoundary() {
        List<Position> ps = List.of(
                at(0, LAT_A - 0.003, LON_A, 40f),   // 333 m away, approaching
                at(15, LAT_A, LON_A, 3f),           // arrived
                at(30, LAT_A + 0.0001, LON_A, 0f),
                at(45, LAT_A, LON_A, 0f),
                at(60, LAT_A + 0.003, LON_A, 35f)); // left
        List<Visit> v = detector.detect(ps, List.of(STOP_A));
        assertThat(v).hasSize(1);
        assertThat(v.get(0).stop().name()).isEqualTo("Stop A");
        assertThat(v.get(0).arrival()).isEqualTo(T0.plusSeconds(15));
        assertThat(v.get(0).lastInside()).isEqualTo(T0.plusSeconds(45));
        assertThat(v.get(0).departure()).isEqualTo(T0.plusSeconds(60));
        assertThat(v.get(0).entryBoundary()).isEqualTo(T0);
    }

    @Test
    void drivingStraightPastAStopIsNotAVisit() {
        List<Position> ps = List.of(
                at(0, LAT_A - 0.002, LON_A, 50f),
                at(10, LAT_A, LON_A, 50f),          // inside once, fast, no dwell
                at(20, LAT_A + 0.002, LON_A, 50f));
        assertThat(detector.detect(ps, List.of(STOP_A))).isEmpty();
    }

    @Test
    void jitterAtTheEdgeDoesNotSplitTheVisit() {
        // 60 m from the centre is outside the 50 m entry radius but inside the 80 m exit zone (hysteresis).
        double edge = LAT_A + 0.00054;
        List<Position> ps = List.of(
                at(0, LAT_A, LON_A, 0f),
                at(15, edge, LON_A, 0f),
                at(30, LAT_A, LON_A, 0f),
                at(45, edge, LON_A, 0f),
                at(60, LAT_A, LON_A, 0f),
                at(75, LAT_A + 0.003, LON_A, 30f));
        assertThat(detector.detect(ps, List.of(STOP_A))).hasSize(1);
    }

    @Test
    void repeatedIdenticalPositionsAreOneVisit() {
        List<Position> ps = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            ps.add(at(i * 15, LAT_A, LON_A, 0f));
        }
        List<Visit> v = detector.detect(ps, List.of(STOP_A));
        assertThat(v).hasSize(1);
        assertThat(v.get(0).departure()).isNull(); // still there
        assertThat(v.get(0).entryBoundary()).isNull(); // already there at the first position
    }

    @Test
    void visitsToSeveralStopsInOrder() {
        List<Position> ps = List.of(
                at(0, LAT_A, LON_A, 0f),
                at(30, LAT_A, LON_A, 0f),
                at(60, 17.3875, 78.4884, 40f),      // between the stops
                at(120, 17.390000, 78.490000, 2f),
                at(150, 17.390000, 78.490000, 0f),
                at(180, 17.3925, 78.4920, 40f));
        List<Visit> v = detector.detect(ps, List.of(STOP_A, STOP_B));
        assertThat(v).extracting(x -> x.stop().name()).containsExactly("Stop A", "Stop B");
        assertThat(v.get(1).arrival()).isEqualTo(T0.plusSeconds(120));
    }

    @Test
    void returningToTheSameStopLaterIsASecondVisit() {
        List<Position> ps = List.of(
                at(0, LAT_A, LON_A, 0f), at(30, LAT_A, LON_A, 0f),
                at(60, LAT_A + 0.01, LON_A, 40f),   // 1.1 km away
                at(120, LAT_A, LON_A, 0f), at(150, LAT_A, LON_A, 0f));
        assertThat(detector.detect(ps, List.of(STOP_A))).hasSize(2);
    }

    @Test
    void aGpsGapEndsTheVisitWithoutInventingADeparture() {
        List<Position> ps = List.of(
                at(0, LAT_A - 0.003, LON_A, 40f),
                at(15, LAT_A, LON_A, 0f),
                at(30, LAT_A, LON_A, 0f),
                at(30 + 600, LAT_A + 0.01, LON_A, 40f)); // 10 minutes of silence
        List<Visit> v = detector.detect(ps, List.of(STOP_A));
        assertThat(v).hasSize(1);
        assertThat(v.get(0).departure()).isNull();
        assertThat(v.get(0).lastInside()).isEqualTo(T0.plusSeconds(30));
    }

    @Test
    void noPositionsOrNoStopsMeansNoVisits() {
        assertThat(detector.detect(List.of(), List.of(STOP_A))).isEmpty();
        assertThat(detector.detect(List.of(at(0, LAT_A, LON_A, 0f), at(60, LAT_A, LON_A, 0f)), List.of())).isEmpty();
    }

    @Test
    void areaStopUsesThePolygon() {
        List<LatLon> square = List.of(new LatLon(17.0, 78.0), new LatLon(17.0, 78.001),
                new LatLon(17.001, 78.001), new LatLon(17.001, 78.0));
        Stop area = new Stop(3, "Depot", true, StopGeometry.centroid(square), square, 0);
        assertThat(area.inEntryZone(17.0005, 78.0005)).isTrue();
        assertThat(area.inEntryZone(17.002, 78.0005)).isFalse();
        // 0.0002 deg (~22 m) outside the edge: still within the 30 m exit margin.
        assertThat(area.inExitZone(17.0012, 78.0005, 30)).isTrue();
        assertThat(area.inExitZone(17.002, 78.0005, 30)).isFalse();
        List<Visit> v = detector.detect(List.of(at(0, 17.0005, 78.0005, 0f), at(30, 17.0005, 78.0005, 0f)), List.of(area));
        assertThat(v).hasSize(1);
        assertThat(v.get(0).stop().lat6()).isEqualByComparingTo("17.000500");
    }

    @Test
    void distanceIsInMetres() {
        assertThat(StopGeometry.distanceM(17.0, 78.0, 17.001, 78.0)).isBetween(110.0, 112.0);
    }

    private static Stop point(long id, String name, double lat, double lon) {
        return new Stop(id, name, false, new LatLon(lat, lon), List.of(), 50);
    }

    private static Position at(int seconds, double lat, double lon, Float speed) {
        return new Position(T0.plusSeconds(seconds), lat, lon, speed);
    }
}
