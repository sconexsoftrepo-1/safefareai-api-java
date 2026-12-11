package com.safefare.fleet.journey;

import com.safefare.fleet.journey.JourneyMath.Pos;
import com.safefare.fleet.journey.JourneyMath.StopKind;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

class JourneyMathTest {

    private static final Instant T0 = Instant.parse("2026-11-20T08:00:00Z");
    private static final double LAT = 17.40;
    private static final double LON = 78.40;
    /** Degrees of longitude per km at LAT. */
    private static final double LON_PER_KM = 1 / (111.32 * Math.cos(Math.toRadians(LAT)));
    private static final Duration GAP = Duration.ofMinutes(3);

    /** Moving east at 36 km/h: one point every 15 s, 150 m apart, for {@code n} points. */
    private static List<Pos> drive(Instant from, int n) {
        List<Pos> out = new ArrayList<>();
        for (int k = 0; k < n; k++) {
            out.add(new Pos(from.plusSeconds(15L * k), LAT, LON + 0.150 * k * LON_PER_KM, 36f, true));
        }
        return out;
    }

    @Test
    void partialDistanceIsCountedOnlyWhenGpsCoversTheWholeWindow() {
        List<Pos> points = drive(T0, 41); // 600 s, 6.0 km
        JourneyMath.Distance d = JourneyMath.distance(points, T0, T0.plusSeconds(600), GAP);
        assertThat(d.isolated()).isTrue();
        assertThat(d.km().doubleValue()).isCloseTo(6.0, within(0.02));

        // the window starts 10 minutes before the first point: the part before is not known
        assertThat(JourneyMath.distance(points, T0.minus(Duration.ofMinutes(10)), T0.plusSeconds(600), GAP))
                .isEqualTo(new JourneyMath.Distance(null, false));
        // a 5 minute hole in the middle
        List<Pos> holed = new ArrayList<>(points.subList(0, 10));
        holed.addAll(drive(T0.plusSeconds(450), 10));
        assertThat(JourneyMath.distance(holed, T0, T0.plusSeconds(585), GAP).isolated()).isFalse();
        // no point at all
        assertThat(JourneyMath.distance(List.of(), T0, T0.plusSeconds(60), GAP).isolated()).isFalse();
    }

    @Test
    void engineOffInOnePlaceIsAStopButNeverConfirmedAutomatically() {
        List<Pos> parked = new ArrayList<>();
        for (int s = 0; s <= 1200; s += 60) {
            parked.add(new Pos(T0.plusSeconds(s), LAT + 0.0002, LON, 0f, false)); // ~22 m away, engine off
        }
        JourneyMath.StopEvidence e = JourneyMath.classify(T0, T0.plusSeconds(1200), LAT, LON, LAT, LON, parked, 150);
        assertThat(e.kind()).isEqualTo(StopKind.STOP);
        assertThat(e.locationSource()).isEqualTo("GPS");
        assertThat(e.engineOffSeconds()).isEqualTo(1200);
        assertThat(e.driftM()).isLessThan(50);
        assertThat(e.lat()).isCloseTo(LAT + 0.0002, within(1e-6));
    }

    @Test
    void silentTrackerButSameRestartPlaceIsStillAStop() {
        JourneyMath.StopEvidence e = JourneyMath.classify(T0, T0.plusSeconds(1800), LAT, LON, LAT, LON + 0.0005,
                List.of(), 150);
        assertThat(e.kind()).isEqualTo(StopKind.STOP); // ~53 m: restarted where it stopped
        assertThat(e.locationSource()).isEqualTo("TRIP_END");
        assertThat(e.maxGapSeconds()).isEqualTo(1800);
        assertThat(e.engineOffSeconds()).isNull();
    }

    @Test
    void movedWithoutATripOrNoEvidenceIsATrackingGap() {
        // next trip begins 5 km away: the vehicle drove while untracked
        JourneyMath.StopEvidence moved = JourneyMath.classify(T0, T0.plusSeconds(1800), LAT, LON, LAT, LON + 5 * LON_PER_KM,
                List.of(), 150);
        assertThat(moved.kind()).isEqualTo(StopKind.TRACKING_GAP);
        assertThat(moved.driftM()).isGreaterThan(4900);

        // points show it drifting 400 m
        List<Pos> creeping = List.of(new Pos(T0.plusSeconds(60), LAT, LON, 3f, true),
                new Pos(T0.plusSeconds(120), LAT, LON + 0.4 * LON_PER_KM, 3f, true));
        assertThat(JourneyMath.classify(T0, T0.plusSeconds(300), LAT, LON, null, null, creeping, 150).kind())
                .isEqualTo(StopKind.TRACKING_GAP);

        // nothing known about where it went
        JourneyMath.StopEvidence none = JourneyMath.classify(T0, T0.plusSeconds(600), LAT, LON, null, null, List.of(), 150);
        assertThat(none.kind()).isEqualTo(StopKind.TRACKING_GAP);
        assertThat(JourneyMath.classify(T0, T0.plusSeconds(600), null, null, null, null, List.of(), 150).lat()).isNull();
    }

    @Test
    void routeIsThinnedKeepingFirstAndLast() {
        List<Pos> many = drive(T0, 5000);
        List<JourneyService.RoutePoint> thin = JourneyService.thin(many);
        assertThat(thin).hasSizeLessThanOrEqualTo(JourneyService.MAX_ROUTE_POINTS + 1);
        assertThat(thin.get(0).time()).isEqualTo(T0);
        assertThat(thin.get(thin.size() - 1).time()).isEqualTo(many.get(4999).time());
        assertThat(JourneyService.thin(drive(T0, 3))).hasSize(3);
        assertThat(JourneyService.thin(List.of())).isEmpty();
    }
}
